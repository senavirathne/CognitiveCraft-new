package cc;

import java.util.*;
import java.util.function.BooleanSupplier;
import cc.contract.Cells;
import cc.contract.Tasks;
import cc.execution.movement.Contract.*;
import cc.execution.movement.BatchRoute;
import cc.execution.movement.Learned;
import cc.execution.targetlookup.Contract.Scan;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.phys.Vec3;

/** Host-thread handle for one exact navigation. Never commandeer an unrelated path. */
final class FabricMovement implements Learned.ManagedNavigator {
    private static final long PATH_MEMORY_TICKS = 40 + 20;
    private static final double SOURCE_FINAL_SPEED = .35;
    private static final double PICKUP_STANCE_BRAKING_DISTANCE = .32;
    private static final double PICKUP_STANCE_BRAKING_SPEED = .16;
    private static final double PICKUP_STANCE_FINAL_DISTANCE = .09;
    private static final double PICKUP_STANCE_FINAL_SPEED = .11;
    private static final double PICKUP_STANCE_STOP_SPEED = .05;
    private static final double PICKUP_STANCE_BRAKING_ALLOWANCE = 2.4;
    private static final int MAX_ROUTE_TARGETS = 8 * (1 + 4);
    private final ServerPlayer player;
    private final Villager actor;
    private final BooleanSupplier connected;
    private final BooleanSupplier targetCurrent;
    private final BlockPos target;
    private final boolean coordinateNativePath;
    private final Optional<Learned.Intent> effectArrival;
    private Path owned;
    private Path reservation;
    private long reservationTick = -1;
    private boolean stopped;

    private FabricMovement(ServerPlayer player, Villager actor, BlockPos target,
                           BooleanSupplier connected, BooleanSupplier targetCurrent, boolean coordinateNativePath,
                           Optional<Learned.Intent> effectArrival) {
        this.player = player;
        this.actor = actor;
        this.target = target;
        this.connected = connected;
        this.targetCurrent = targetCurrent;
        this.coordinateNativePath = coordinateNativePath;
        this.effectArrival = effectArrival;
    }

    static Optional<Navigator> bind(ServerPlayer player,Ticket ticket,Cells.Sample sample,BooleanSupplier connected){
        var g=ticket.grant();
        if(!ticket.matches(sample.read().context()) || !g.equals(sample.read().grant()) || !sample.source() ||
            !sample.point().equals(g.first()) || sample.revision()!=player.level().getLevelData().getGameTime() ||
            !(player.level().getEntity(g.actor()) instanceof Villager actor))return Optional.empty();
        var result = new FabricMovement(player, actor, block(sample.point()), connected, () ->
            sourceCurrent(player, sample.read(), sample.point(), sample.state()), false, Optional.empty());
        return result.permitted()?Optional.of(result):Optional.empty();
    }

    static Optional<Learned.Target> destinationApproach(ServerPlayer player, Tasks.Read read,
                                                        BooleanSupplier connected) {
        var level = player.level();
        var grant = read.grant();
        var chest = block(grant.target());
        if (nativeActor(player, read, connected).isEmpty()
            || !player.mayInteract(level, chest) || FabricInventoryRead.loadedChest(player, chest).isEmpty()) {
            return Optional.empty();
        }
        for (var direction : Direction.Plane.HORIZONTAL) {
            var standing = chest.relative(direction);
            if (walkableApproach(player, standing)) {
                return Optional.of(new Learned.Target(Learned.Purpose.DESTINATION,
                    new Tasks.Point(standing.getX(), standing.getY(), standing.getZ()),
                    level.getLevelData().getGameTime(), Optional.empty()));
            }
        }
        return Optional.empty();
    }

    static Optional<BatchRoute.Evidence> batchEvidence(ServerPlayer player, Tasks.Read read, Scan field,
                                                       BooleanSupplier connected) {
        return batchEvidence(player, read, field, false, connected);
    }

    static Optional<BatchRoute.Evidence> batchEvidence(ServerPlayer player, Tasks.Read read, Scan field,
                                                       boolean checkedStances, BooleanSupplier connected) {
        var actor = nativeActor(player, read, connected).orElse(null);
        if (actor == null || field.request() != read || FabricWorld.sources(player, read, true).filter(field::equals).isEmpty()) {
            return Optional.empty();
        }
        var itemId = Identifier.tryParse(read.grant().item());
        if (itemId == null) return Optional.empty();
        var item = BuiltInRegistries.ITEM.getOptional(itemId).orElse(null);
        if (item == null || item.getDefaultInstance().isEmpty()) return Optional.empty();
        var cells = BatchRoute.selectedCells(field);
        var sources = new ArrayList<Learned.Target>();
        for (int index = 0; index < cells.size(); index++) {
            var first = cells.get(index);
            var single = new Learned.Target(Learned.Purpose.SOURCE, first, field.revision(), field.cells().get(first));
            if (standingFooting(player, actor, single)) sources.add(single);
            for (var second : cells.subList(index + 1, cells.size())) {
                if (first.y() != second.y() || Math.abs(first.x() - second.x()) + Math.abs(first.z() - second.z()) != 1) {
                    continue;
                }
                var stance = checkedStances ? pairedPickupStance(player, first, second)
                    : Optional.<Learned.PickupStance>empty();
                if (checkedStances && stance.isEmpty()) continue;
                var other = new Learned.AdjacentCrop(second, field.cells().get(second).orElseThrow(), stance);
                var pair = new Learned.Target(Learned.Purpose.SOURCE, first, field.revision(), field.cells().get(first),
                    Optional.of(other));
                if (standingFooting(player, actor, pair)) sources.add(pair);
            }
        }
        return Optional.of(new BatchRoute.Evidence(field, FabricWorld.space(actor.getInventory(), item.getDefaultInstance()),
            sources));
    }

    /** Price bounded, flat loaded corridors without taking a native navigation or changing the world. */
    static Map<BatchRoute.Leg, BatchRoute.MotionEstimate> batchMotionEstimates(ServerPlayer player,
            BatchRoute.Evidence evidence, Learned.Target destination, BooleanSupplier connected) {
        var field = evidence.field();
        var read = field.request();
        var actor = nativeActor(player, read, connected).orElse(null);
        var sources = evidence.sources();
        int plane = destination.approach().y();
        if (actor == null || sources.isEmpty() || sources.size() > MAX_ROUTE_TARGETS
                || destination.revision() != field.revision()
                || field.revision() != player.level().getLevelData().getGameTime()
                || actor.getX() != field.x() || actor.getY() != field.y() || actor.getZ() != field.z()
                || Math.abs(field.y() - plane) > .5) {
            return Map.of();
        }
        var origin = new RoutePosition(field.x(), field.z());
        var starts = new LinkedHashMap<Learned.Target, RoutePosition>();
        for (var source : sources) {
            if (source.approach().y() == plane) starts.put(source, new RoutePosition(source.standingX(), source.standingZ()));
        }
        var targets = new ArrayList<>(starts.keySet());
        targets.add(destination);
        var estimates = new HashMap<BatchRoute.Leg, BatchRoute.MotionEstimate>();
        var footing = new HashMap<BlockPos, Boolean>();
        for (var target : targets) {
            var goal = block(target.approach());
            var steps = corridorDistances(goal, point -> footing.computeIfAbsent(point,
                cell -> routeFooting(player, actor, cell)));
            priceLeg(estimates, Optional.empty(), origin, target, steps, plane);
            for (var start : starts.entrySet()) {
                if (!start.getKey().equals(target)) {
                    priceLeg(estimates, Optional.of(start.getKey()), start.getValue(), target, steps, plane);
                }
            }
        }
        return Map.copyOf(estimates);
    }

    private record RoutePosition(double x, double z) {
        BlockPos cell(int y) { return new BlockPos((int) Math.floor(x), y, (int) Math.floor(z)); }
    }

    private static boolean routeFooting(ServerPlayer player, Villager actor, BlockPos cell) {
        var height = footingHeight(player, actor, cell);
        if (height.isEmpty() || Math.abs(height.orElseThrow() - cell.getY()) > .125) return false;
        var standing = actor.getBoundingBox().move(cell.getX() + .5 - actor.getX(),
            height.orElseThrow() - actor.getY(), cell.getZ() + .5 - actor.getZ());
        return player.level().getWorldBorder().isWithinBounds(standing) && player.level().noCollision(actor, standing);
    }

    private static Map<BlockPos, Integer> corridorDistances(BlockPos goal,
            java.util.function.Predicate<BlockPos> passable) {
        if (!passable.test(goal)) return Map.of();
        var distances = new HashMap<BlockPos, Integer>();
        Deque<BlockPos> pending = new ArrayDeque<>();
        pending.add(goal);
        distances.put(goal, 0);
        while (!pending.isEmpty()) {
            var current = pending.removeFirst();
            int distance = distances.get(current);
            if (distance >= 15) continue;
            for (var direction : Direction.Plane.HORIZONTAL) {
                var next = current.relative(direction);
                if (next.distSqr(goal) > 64 || distances.containsKey(next) || !passable.test(next)) continue;
                distances.put(next, distance + 1);
                pending.addLast(next);
            }
        }
        return distances;
    }

    private static void priceLeg(Map<BatchRoute.Leg, BatchRoute.MotionEstimate> estimates,
            Optional<Learned.Target> from, RoutePosition start, Learned.Target target, Map<BlockPos, Integer> distances,
            int plane) {
        var cell = start.cell(plane);
        var steps = distances.get(cell);
        if (steps == null || Math.hypot(start.x() - target.approach().x() - .5,
                start.z() - target.approach().z() - .5) > 8) return;
        double direct = Math.hypot(start.x() - target.standingX(), start.z() - target.standingZ());
        double walking = steps == 0 ? direct : steps
            + Math.hypot(start.x() - cell.getX() - .5, start.z() - cell.getZ() - .5)
            + Math.hypot(target.standingX() - target.approach().x() - .5,
                target.standingZ() - target.approach().z() - .5);
        int ticks = 5 + (int) Math.ceil(5 * walking);
        if (ticks <= PATH_MEMORY_TICKS) estimates.put(new BatchRoute.Leg(from, target),
            new BatchRoute.MotionEstimate(ticks, Math.max(direct, walking)));
    }

    static Optional<Navigator> bindLearned(ServerPlayer player, Learned.Confirmation confirmed,
                                           long tick, BooleanSupplier connected) {
        var intent = confirmed.intent();
        var read = intent.read();
        var level = player.level();
        var target = intent.target();
        var at = block(target.approach());
        if (!confirmed.permits(intent, tick) || target.revision() > level.getLevelData().getGameTime()) {
            return Optional.empty();
        }
        var actor = nativeActor(player, read, connected).orElse(null);
        if (actor == null) return Optional.empty();
        BooleanSupplier current;
        if (target.purpose() == Learned.Purpose.SOURCE) {
            current = target.adjacentCrop().isPresent()
                ? () -> pairedSourceCurrent(player, actor, read, target)
                : () -> sourceCurrent(player, read, target.approach(), target.crop().orElseThrow());
        } else {
            var chest = block(read.grant().target());
            var destination = FabricInventoryRead.loadedChest(player, chest).orElse(null);
            if (destination == null) return Optional.empty();
            current = () -> walkableApproach(player, at) && player.mayInteract(level, chest)
                && FabricInventoryRead.loadedChest(player, chest).orElse(null) == destination;
        }
        Optional<Learned.Intent> effectArrival = intent.effectReach() ? Optional.of(intent) : Optional.empty();
        var result = new FabricMovement(player, actor, at, connected, current, true, effectArrival);
        return result.permitted() ? Optional.of(result) : Optional.empty();
    }

    private static BlockPos block(Tasks.Point position) {
        return new BlockPos(position.x(), position.y(), position.z());
    }

    private static boolean sourceCurrent(ServerPlayer player, Tasks.Read read, Tasks.Point point, Cells.State expected) {
        return FabricWorld.sources(player, read, true)
            .filter(scan -> Optional.of(expected).equals(scan.cells().get(point))).isPresent();
    }

    private static boolean pairedSourceCurrent(ServerPlayer player, Villager actor, Tasks.Read read,
                                               Learned.Target target) {
        var second = target.adjacentCrop().orElseThrow();
        var scan = FabricWorld.sources(player, read, true).orElse(null);
        if (scan == null || !target.crop().equals(scan.cells().get(target.approach()))
            || !Optional.of(second.state()).equals(scan.cells().get(second.point()))) return false;
        return standingFooting(player, actor, target) && pickupStanceCurrent(player, target);
    }

    private static boolean pickupStanceCurrent(ServerPlayer player, Learned.Target target) {
        var stance = target.pickupStance();
        return stance.isEmpty()
            || stance.equals(pairedPickupStance(player, target.approach(), target.adjacentCrop().orElseThrow().point()));
    }

    private static Optional<Learned.PickupStance> pairedPickupStance(ServerPlayer player, Tasks.Point first,
                                                                    Tasks.Point second) {
        var axis = first.x() < second.x() ? Direction.EAST : first.x() > second.x() ? Direction.WEST
            : first.z() < second.z() ? Direction.SOUTH : Direction.NORTH;
        boolean closedFirst = closesDropBoundary(player, block(first), axis.getOpposite());
        boolean closedSecond = closesDropBoundary(player, block(second), axis);
        if (closedFirst && closedSecond) return Optional.of(Learned.PickupStance.CENTERED);
        if (closedFirst) return Optional.of(Learned.PickupStance.TOWARD_SECOND);
        if (closedSecond) return Optional.of(Learned.PickupStance.TOWARD_FIRST);
        return Optional.empty();
    }

    private static boolean closesDropBoundary(ServerPlayer player, BlockPos crop, Direction outward) {
        var outside = crop.relative(outward);
        var sideways = outward.getClockWise();
        for (int across = -1; across <= 1; across++) {
            var foot = outside.relative(sideways, across);
            if (!closedDropCell(player, foot) || !closedDropCell(player, foot.above())) return false;
        }
        return true;
    }

    private static boolean closedDropCell(ServerPlayer player, BlockPos at) {
        var level = player.level();
        return FabricWorld.loaded(player, at) && player.mayInteract(level, at)
            && Block.isShapeFullBlock(level.getBlockState(at).getCollisionShape(level, at));
    }

    private static boolean standingFooting(ServerPlayer player, Villager actor, Learned.Target target) {
        var firstHeight = footingHeight(player, actor, block(target.approach()));
        if (firstHeight.isEmpty() || target.adjacentCrop().filter(other ->
            !firstHeight.equals(footingHeight(player, actor, block(other.point())))).isPresent()) return false;
        var stance = actor.getBoundingBox().move(target.standingX() - actor.getX(),
            firstHeight.orElseThrow() - actor.getY(), target.standingZ() - actor.getZ());
        var level = player.level();
        return level.getWorldBorder().isWithinBounds(stance) && level.noCollision(actor, stance);
    }

    private static Optional<Double> footingHeight(ServerPlayer player, Villager actor, BlockPos crop) {
        var level = player.level();
        var support = crop.below();
        var head = crop.above();
        for (var point : List.of(crop, support, head)) {
            if (!FabricWorld.loaded(player, point) || !player.mayInteract(level, point)
                || !actor.mayInteract(level, point) || !level.mayInteract(actor, point)) return Optional.empty();
        }
        if (!level.getFluidState(crop).isEmpty() || !level.getFluidState(head).isEmpty()) return Optional.empty();
        var faces = level.getBlockState(support).getCollisionShape(level, support).toAabbs();
        if (faces.size() != 1) return Optional.empty();
        var shape = faces.getFirst();
        if (shape.minX != 0 || shape.minZ != 0 || shape.maxX != 1 || shape.maxZ != 1) {
            return Optional.empty();
        }
        return Optional.of(support.getY() + shape.maxY);
    }

    private static Optional<Villager> nativeActor(ServerPlayer player, Tasks.Read read, BooleanSupplier connected) {
        var level = player.level();
        var grant = read.grant();
        if (!level.getServer().isSameThread() || !connected.getAsBoolean() || !player.isAlive()
            || player.isRemoved() || player.isSpectator() || !grant.principal().equals(player.getUUID())
            || !grant.dimension().equals(level.dimension().identifier().toString())
            || !(level.getEntity(grant.actor()) instanceof Villager actor) || actor.level() != level
            || !actor.isAlive() || actor.isRemoved() || actor.isBaby() || actor.isNoAi()
            || !FabricWorld.loaded(player, actor.blockPosition()) || !player.mayInteract(level, actor.blockPosition())) {
            return Optional.empty();
        }
        return Optional.of(actor);
    }

    private static boolean walkableApproach(ServerPlayer player, BlockPos position) {
        var level = player.level();
        var head = position.above();
        var footing = position.below();
        return FabricWorld.loaded(player, position) && player.mayInteract(level, position)
            && FabricWorld.loaded(player, head) && player.mayInteract(level, head)
            && FabricWorld.loaded(player, footing) && player.mayInteract(level, footing)
            && level.getBlockState(position).isAir() && level.getBlockState(head).isAir()
            && level.getBlockState(footing).isFaceSturdy(level, footing, Direction.UP);
    }

    public Position position(long tick){
        if(actor.level()!=player.level() || actor.isRemoved() || !actor.isAlive())throw new IllegalStateException();
        return new Position(tick,actor.getX(),actor.getY(),actor.getZ());
    }
    public boolean permitted(){
        if(!connected.getAsBoolean() || actor.isPassenger() || actor.isSleeping() ||
            player.level().getEntity(actor.getUUID())!=actor || actor.isLeashed() ||
            actor.distanceToSqr(target.getX()+.5,target.getY(),target.getZ()+.5)>64)return false;
        if (!targetCurrent.getAsBoolean()) return false;
        if (stopped) return isolated();
        return owned == null || actor.getNavigation().getPath() == owned && allowed(owned) && holdsNativePath();
    }
    private boolean allowed(Path path){
        if(!path.canReach() || !target.equals(path.getTarget()) || path.getNodeCount()<1 ||
            path.getNodeCount()>16)return false;
        for(int i=0;i<path.getNodeCount();i++){
            var p=path.getNodePos(i);
            if(!FabricWorld.loaded(player,p) || !player.mayInteract(player.level(),p) ||
                p.distSqr(target)>64)return false;
        }
        return path.getNodePos(path.getNodeCount()-1).equals(target);
    }
    @Override
    public boolean waitingForNativeOwner() {
        return coordinateNativePath && owned == null
            && (!actor.getNavigation().isDone() || actor.getBrain().hasMemoryValue(MemoryModuleType.PATH));
    }

    public boolean start(){
        var navigation=actor.getNavigation();
        if(owned!=null || !permitted() || !navigation.isDone() || !actor.onGround())return false;
        var brain = actor.getBrain();
        if (coordinateNativePath && brain.hasMemoryValue(MemoryModuleType.PATH)) return false;
        // Vanilla's bounded search uses the requested range plus an eight-block margin.
        var here=actor.blockPosition();
        for(int x=-16;x<=16;x+=16)for(int z=-16;z<=16;z+=16)
            if(!FabricWorld.loaded(player,here.offset(x,0,z)))return false;
        var path=navigation.createPath(target,0,8);
        if(path==null || !allowed(path) || !permitted())return false;
        if (coordinateNativePath) {
            if (!claimNativePath(brain, path)) return false;
            reservation = path;
            reservationTick = actor.level().getGameTime();
        }
        owned=path;
        effectArrival.ifPresent(intent -> {
            var finalPath = FabricPathArrival.of(path);
            finalPath.cc$requireArrival(() -> {
                if (!holdsNativePath() || !connected.getAsBoolean()) return true;
                boolean reached = intent.reached(new Position(actor.level().getGameTime(),
                    actor.getX(), actor.getY(), actor.getZ())) && readyToStopAtStance();
                if (!reached && intent.sourceBraking() && intent.target().pickupStance().isEmpty()
                    && navigation.getPath() == path) {
                    navigation.setSpeedModifier(SOURCE_FINAL_SPEED);
                }
                return reached;
            });
            var landing = intent.target();
            if (landing.adjacentCrop().isPresent()) {
                var offset = new Vec3(landing.standingX() - (target.getX() + .5), 0,
                    landing.standingZ() - (target.getZ() + .5));
                finalPath.cc$offsetFinalWaypoint(actor, offset, () -> navigation.getPath() == path
                    && holdsNativePath() && connected.getAsBoolean());
            }
        });
        if(navigation.moveTo(path,.65) && navigation.getPath()==owned && allowed(owned))return true;
        // Once submitted, even a failed acknowledgement needs a single owned stop and a fence.
        throw new IllegalStateException("unconfirmed navigation");
    }
    @Override
    public boolean still() {
        return owned == null && !stopped && permitted() && actor.onGround() && actor.getNavigation().isDone()
            && actor.getDeltaMovement().horizontalDistanceSqr() == 0;
    }
    public boolean following(){return owned!=null && !stopped && !actor.getNavigation().isDone();}

    private boolean checkedStance() {
        return effectArrival.map(Learned.Intent::target).flatMap(Learned.Target::pickupStance).isPresent();
    }

    private boolean readyToStopAtStance() {
        if (!checkedStance()) return true;
        var delta = actor.getDeltaMovement();
        if (!actor.onGround() || delta.horizontalDistanceSqr() > PICKUP_STANCE_STOP_SPEED * PICKUP_STANCE_STOP_SPEED)
            return false;
        var endpoint = actor.position().add(delta.x * PICKUP_STANCE_BRAKING_ALLOWANCE, 0,
            delta.z * PICKUP_STANCE_BRAKING_ALLOWANCE);
        // The movement result still requires observed rest inside the native stance.
        return effectArrival.orElseThrow().settled(new Position(actor.level().getGameTime(),
            endpoint.x, endpoint.y, endpoint.z));
    }

    @Override public boolean prepareLanding(Position at) {
        if (!checkedStance()) return true;
        var navigation = actor.getNavigation();
        if (stopped || owned == null || navigation.getPath() != owned || !holdsNativePath()) return false;
        var target = effectArrival.orElseThrow().target();
        double remaining = Math.hypot(at.x() - target.standingX(), at.z() - target.standingZ());
        if (remaining < PICKUP_STANCE_FINAL_DISTANCE) {
            navigation.setSpeedModifier(PICKUP_STANCE_FINAL_SPEED);
        } else if (remaining < PICKUP_STANCE_BRAKING_DISTANCE) {
            navigation.setSpeedModifier(PICKUP_STANCE_BRAKING_SPEED);
        }
        return readyToStopAtStance();
    }
    public boolean stop(){
        var navigation=actor.getNavigation();
        if(!stopped && owned!=null && navigation.getPath()==owned)navigation.stop();
        stopped=true;
        return owned!=null && navigation.getPath()==null;
    }
    public boolean isolated(){
        return stopped && owned!=null && actor.level()==player.level() && !actor.isRemoved() &&
            actor.isAlive() && actor.level().getEntity(actor.getUUID())==actor &&
            !actor.isLeashed() && !actor.isPassenger() && !actor.isSleeping() &&
            actor.getNavigation().getPath()==null && holdsNativePath();
    }

    private boolean holdsNativePath() {
        return !coordinateNativePath || reservation != null
            && actor.getBrain().getMemory(MemoryModuleType.PATH).orElse(null) == reservation;
    }

    // Native MoveToTargetSink starts only while this slot is empty.
    static boolean claimNativePath(Brain<?> brain, Path path) {
        if (brain.hasMemoryValue(MemoryModuleType.PATH)) return false;
        brain.setMemoryWithExpiry(MemoryModuleType.PATH, path, PATH_MEMORY_TICKS);
        return brain.getMemory(MemoryModuleType.PATH).orElse(null) == path;
    }

    static void releaseNativePath(Brain<?> brain, Path path) {
        if (brain.getMemory(MemoryModuleType.PATH).orElse(null) == path) brain.eraseMemory(MemoryModuleType.PATH);
    }

    @Override public boolean retainArrival() {
        if (!coordinateNativePath) return true;
        if (owned != null) return isolated();
        if (!still()) return false;
        // Reserve the native owner at rest without sending a path to navigation.
        var atRest = new Path(List.of(), target, true);
        if (!claimNativePath(actor.getBrain(), atRest)) return false;
        reservation = atRest;
        reservationTick = actor.level().getGameTime();
        return true;
    }

    @Override public boolean arrivalHeld() {
        return actor.level() == player.level() && !actor.isRemoved() && actor.isAlive()
            && actor.getNavigation().isDone() && holdsNativePath()
            && effectArrival.map(intent -> pickupStanceCurrent(player, intent.target())).orElse(true);
    }

    @Override public long remainingArrivalTicks() {
        if (!coordinateNativePath || !arrivalHeld()) return 0;
        long now = actor.level().getGameTime();
        if (reservationTick < 0 || now < reservationTick) return 0;
        long originalRemainder = PATH_MEMORY_TICKS - (now - reservationTick);
        long memoryRemainder = actor.getBrain().getTimeUntilExpiry(MemoryModuleType.PATH);
        return Math.max(0, Math.min(originalRemainder, memoryRemainder));
    }

    @Override public void release() {
        if (owned != null && effectArrival.isPresent()) FabricPathArrival.of(owned).cc$releaseArrival();
        if (reservation != null) {
            releaseNativePath(actor.getBrain(), reservation);
            reservation = null;
            reservationTick = -1;
        }
    }
}
