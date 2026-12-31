package cc;

import cc.execution.deposit.Contract.Destination;
import cc.execution.deposit.Contract.TransferChange;
import cc.execution.deposit.Contract.TransferOutcome;
import cc.execution.deposit.Contract.TransferReport;
import cc.execution.deposit.Contract.TransferTicket;
import cc.execution.inventoryread.Contract.Slots;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import cc.execution.deposit.BatchDeposit;
import cc.execution.deposit.LearnedDeposit;
import cc.execution.inventoryread.Contract.Stock;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import static cc.execution.inventoryread.Contract.DESTINATION_SLOTS;

/** Performs one reachable transfer from the exact credited carried slot. */
final class FabricDeposit implements Destination {
    private final ServerPlayer player;
    private final ServerLevel level;
    private final Villager actor;
    private final ChestBlockEntity chest;
    private final BlockPos target;
    private final TransferTicket ticket;
    private final BooleanSupplier connected;
    private boolean used;

    private FabricDeposit(ServerPlayer player, Villager actor, ChestBlockEntity chest, BlockPos target,
                          TransferTicket ticket, BooleanSupplier connected) {
        this.player = player;
        this.level = player.level();
        this.actor = actor;
        this.chest = chest;
        this.target = target;
        this.ticket = ticket;
        this.connected = connected;
    }

    static Optional<Destination> bind(ServerPlayer player, TransferTicket ticket, BooleanSupplier connected) {
        return locate(player, ticket, connected).map(handle -> handle);
    }

    static Optional<LearnedDeposit.Destination> bindLearned(ServerPlayer player, LearnedDeposit.Ticket ticket,
                                                            BooleanSupplier connected) {
        return locate(player, ticket.transfer(), connected).map(handle -> (wanted, tick, current) ->
            ticket.equals(wanted) ? handle.performLearned(ticket, tick, current)
                : new LearnedDeposit.Report(wanted, TransferOutcome.DENIED));
    }

    static Optional<BatchDeposit.Destination> bindBatch(ServerPlayer player, BatchDeposit.Ticket ticket,
                                                        BooleanSupplier connected) {
        return locate(player, ticket.transfer(), connected).map(handle -> (wanted, tick, current) ->
            ticket.equals(wanted) ? handle.performBatch(ticket, tick, current)
                : new BatchDeposit.Report(wanted, TransferOutcome.DENIED));
    }

    private static Optional<FabricDeposit> locate(ServerPlayer player, TransferTicket ticket, BooleanSupplier connected) {
        var level = player.level();
        var grant = ticket.pickup().ticket().origin().ticket().grant();
        if (!level.getServer().isSameThread() ||
            !(level.getEntity(grant.actor()) instanceof Villager actor)) return Optional.empty();
        var point = grant.target();
        var pos = new BlockPos(point.x(), point.y(), point.z());
        var chest = FabricInventoryRead.loadedChest(player, pos);
        if (chest.isEmpty()) return Optional.empty();
        var handle = new FabricDeposit(player, actor, chest.get(), pos, ticket, connected);
        return handle.permitted() ? Optional.of(handle) : Optional.empty();
    }

    private boolean permitted() {
        // A queued path can coexist with an actor at physical rest.
        var grant = ticket.pickup().ticket().origin().ticket().grant();
        if (!level.getServer().isSameThread() || !connected.getAsBoolean() ||
            player.level() != level || !player.isAlive() || player.isRemoved() || player.isSpectator() ||
            !player.mayBuild() || !player.getUUID().equals(grant.principal()) ||
            !level.dimension().identifier().toString().equals(grant.dimension()) ||
            actor.level() != level || level.getEntity(grant.actor()) != actor ||
            !actor.isAlive() || actor.isRemoved() || actor.isNoAi() || actor.isBaby() ||
            actor.isSleeping() || actor.isPassenger() || actor.isLeashed() ||
            !actor.onGround() || actor.getDeltaMovement().horizontalDistanceSqr() != 0 ||
            !level.getGameRules().get(GameRules.MOB_GRIEFING) ||
            !FabricWorld.loaded(player, actor.blockPosition()) || !FabricWorld.loaded(player, target) ||
            !player.mayInteract(level, actor.blockPosition()) || !player.mayInteract(level, target) ||
            !actor.mayInteract(level, target) || !level.mayInteract(actor, target) ||
            !LearnedDeposit.inReach(grant.target(), actor.getX(), actor.getY(), actor.getZ()) ||
            FabricInventoryRead.loadedChest(player, target).filter(current -> current == chest).isEmpty()) return false;
        var from = actor.blockPosition();
        if (!FabricWorld.loaded(player, new BlockPos(target.getX(), from.getY(), from.getZ())) ||
            !FabricWorld.loaded(player, new BlockPos(from.getX(), from.getY(), target.getZ()))) return false;
        var ray = level.clip(new ClipContext(actor.getEyePosition(), Vec3.atCenterOf(target),
            ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, actor));
        return ray.getType() == HitResult.Type.MISS || ray.getBlockPos().equals(target);
    }

    private int creditedSlot() {
        var custody = ticket.pickup().change().orElseThrow();
        for (int index = 0; index < custody.after().slots().size(); index++) {
            if (!custody.before().slots().get(index).equals(custody.after().slots().get(index))) return index;
        }
        throw new IllegalStateException("missing credited slot");
    }

    private static int insertionSlot(Slots view, String item) {
        for (int index = 0; index < view.ordered().size(); index++) {
            var slot = view.ordered().get(index);
            var stack = slot.stack();
            if (slot.acceptsItem() && stack.count() < slot.stackLimit() &&
                (stack.count() == 0 || stack.item().equals(item))) return index;
        }
        return -1;
    }

    private record Measurement(TransferOutcome outcome, Optional<TransferChange> change) {
        Measurement(TransferOutcome outcome) { this(outcome, Optional.empty()); }
    }

    @Override
    public TransferReport perform(TransferTicket expected, long tick, BooleanSupplier current) {
        var custody = ticket.pickup().change().orElseThrow();
        var measured = measure(expected, tick, current, custody.after()::equals);
        try {
            return new TransferReport(ticket, measured.outcome(), measured.change());
        } catch (IllegalArgumentException unproven) {
            return new TransferReport(ticket, TransferOutcome.UNCERTAIN, measured.change());
        }
    }

    private LearnedDeposit.Report performLearned(LearnedDeposit.Ticket expected, long tick, BooleanSupplier current) {
        if (!expected.live(tick) || level.getLevelData().getGameTime() < expected.witness().revision()) {
            return new LearnedDeposit.Report(expected, TransferOutcome.DENIED);
        }
        var measured = measure(expected.transfer(), tick, current, expected::keepsCredit);
        try {
            return new LearnedDeposit.Report(expected, measured.outcome(), measured.change());
        } catch (IllegalArgumentException unproven) {
            return new LearnedDeposit.Report(expected, TransferOutcome.UNCERTAIN);
        }
    }

    private BatchDeposit.Report performBatch(BatchDeposit.Ticket expected, long tick, BooleanSupplier current) {
        if (!expected.live(tick) || level.getLevelData().getGameTime() < expected.revision()) {
            return new BatchDeposit.Report(expected, TransferOutcome.DENIED);
        }
        var measured = measure(expected.transfer(), tick, current, expected::keepsCredit);
        try {
            return new BatchDeposit.Report(expected, measured.outcome(), measured.change());
        } catch (IllegalArgumentException unproven) {
            return new BatchDeposit.Report(expected, TransferOutcome.UNCERTAIN, measured.change());
        }
    }

    private Measurement measure(TransferTicket expected, long tick, BooleanSupplier current, Predicate<Stock> keepsCredit) {
        var denied = new Measurement(TransferOutcome.DENIED);
        if (used || !ticket.equals(expected) || !ticket.live(tick) || !current.getAsBoolean() || !permitted()) return denied;
        var actorBefore = FabricWorld.inventory(actor);
        if (!keepsCredit.test(actorBefore)) return denied;
        var inventory = actor.getInventory();
        int sourceSlot = creditedSlot();
        var stack = inventory.getItem(sourceSlot);
        var requested = stack.copyWithCount(1);
        var before = FabricInventoryRead.slots(chest, requested, DESTINATION_SLOTS);
        if (before.isEmpty()) return denied;
        int targetSlot = insertionSlot(before.get(), ticket.pickup().ticket().source().item());
        if (targetSlot < 0 || !current.getAsBoolean() || !permitted()) return denied;

        long revision = level.getLevelData().getGameTime();
        var existing = chest.getItem(targetSlot).copy();
        used = true;
        var moved = inventory.removeItem(sourceSlot, 1);
        var uncertain = new Measurement(TransferOutcome.UNCERTAIN);
        if (moved.getCount() != 1 || !ItemStack.isSameItemSameComponents(moved, requested) ||
            !current.getAsBoolean() || !permitted() ||
            !FabricInventoryRead.slots(chest, requested, DESTINATION_SLOTS).equals(before)) return uncertain;
        chest.setItem(targetSlot, existing.isEmpty() ? moved : existing.copyWithCount(existing.getCount() + 1));
        if (level.getLevelData().getGameTime() != revision || !permitted()) return uncertain;
        var after = FabricInventoryRead.slots(chest, requested, DESTINATION_SLOTS);
        if (after.isEmpty()) return uncertain;
        var change = new TransferChange(ticket, tick, revision, actorBefore, FabricWorld.inventory(actor),
            before.get(), after.get());
        return new Measurement(TransferOutcome.TRANSFERRED, Optional.of(change));
    }
}
