package cc;

import cc.execution.harvest.Contract.Drop;
import cc.execution.movement.Learned.PickupContact;
import cc.execution.pickup.Contract.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.npc.InventoryCarrier;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.gamerules.GameRules;

/** One synchronous carrier call on the original spawn. Never find a substitute by type or distance. */
final class FabricPickup implements Carrier {
    // Minecraft 26.3 Block drops use ItemEntity.setDefaultPickUpDelay.
    static final int FRESH_DROP_PICKUP_DELAY_TICKS = 10;
    private final ServerLevel level;
    private final ServerPlayer player;
    private final Villager actor;
    private final cc.execution.harvest.Contract.Report origin;
    private final List<ItemEntity> spawns;
    private final BooleanSupplier connected;
    private boolean used;

    FabricPickup(ServerPlayer player,Villager actor,cc.execution.harvest.Contract.Report origin,
                 List<ItemEntity> spawns,BooleanSupplier connected){
        this.player=player;this.level=player.level();this.actor=actor;this.origin=origin;
        this.spawns=List.copyOf(spawns);this.connected=connected;
    }
    static boolean eligible(ServerLevel level,Villager actor,ItemStack stack){
        return actor.isAlive() && !actor.isRemoved() && !actor.isNoAi() && !actor.isBaby() && !actor.isSleeping() &&
            !actor.isPassenger() && !actor.isLeashed() && actor.canPickUpLoot() &&
            level.getGameRules().get(GameRules.MOB_GRIEFING) && actor.wantsToPickUp(level,stack) &&
            actor.getInventory().canAddItem(stack) && FabricWorld.space(actor.getInventory(),stack)>0;
    }
    private ItemEntity entity(Drop drop) {
        int index = origin.change().orElseThrow().drops().indexOf(drop);
        return spawns.get(index);
    }

    Optional<Runnable> holdForConfirmedPickup(UUID world, long remaining, BooleanSupplier current) {
        var grant = origin.ticket().grant();
        if (!grant.world().equals(world) || remaining <= 0 || !level.getServer().isSameThread()
            || !current.getAsBoolean()) return Optional.empty();
        long cutoff = Math.addExact(level.getGameTime(), remaining);
        return origin.change().orElseThrow().drops().stream().filter(drop -> drop.item().equals(grant.item()))
            .findFirst().flatMap(this::observedItem).flatMap(item -> FabricPickupReservation.of(actor)
                .cc$reservePickup(item, cutoff, current));
    }
    private boolean authorized(ItemEntity item){
        var g=origin.ticket().grant();
        var p=g.first();
        var pos=new BlockPos(p.x(),p.y(),p.z());
        return level.getServer().isSameThread() && connected.getAsBoolean() && player.level()==level &&
            player.isAlive() && !player.isRemoved() && !player.isSpectator() && player.mayBuild() &&
            player.getUUID().equals(g.principal()) && level.dimension().identifier().toString().equals(g.dimension()) &&
            actor.level()==level && level.getEntity(g.actor())==actor && actor.getUUID().equals(g.actor()) &&
            FabricWorld.loaded(player,actor.blockPosition()) && player.mayInteract(level,actor.blockPosition()) &&
            FabricWorld.loaded(player,pos) && player.mayInteract(level,pos) && actor.mayInteract(level,pos) &&
            level.mayInteract(actor,pos) && FabricWorld.loaded(player,item.blockPosition()) &&
            player.mayInteract(level,item.blockPosition()) && actor.mayInteract(level,item.blockPosition()) &&
            level.mayInteract(actor,item.blockPosition());
    }
    private Optional<ItemEntity> observedItem(Ticket ticket) {
        return origin.equals(ticket.origin()) ? observedItem(ticket.source()) : Optional.empty();
    }

    private Optional<ItemEntity> observedItem(Drop drop) {
        if (used || !level.getServer().isSameThread()) return Optional.empty();
        var item = entity(drop);
        if (!authorized(item) || item.level() != level || item.isRemoved() || !item.isAlive()
            || level.getEntity(drop.entity()) != item || item.getOwner() != null
            || !drop.equals(FabricHarvest.describe(item)) || !eligible(level, actor, item.getItem())) {
            return Optional.empty();
        }
        // Native pickup moves as much as will fit. A bigger stack must not exceed the single-unit allowance.
        return Math.min(item.getItem().getCount(), FabricWorld.space(actor.getInventory(), item.getItem())) == 1
            ? Optional.of(item) : Optional.empty();
    }

    private boolean inReach(ItemEntity item) {
        return actor.getBoundingBox().inflate(1, 0, 1).intersects(item.getBoundingBox());
    }

    PickupContact contact(Ticket ticket) {
        var item = observedItem(ticket).orElse(null);
        if (item == null) return PickupContact.UNAVAILABLE;
        if (inReach(item)) return PickupContact.IN_REACH;
        return item.hasPickUpDelay() ? PickupContact.WAITING : PickupContact.UNAVAILABLE;
    }

    public Readiness inspect(Ticket ticket) {
        var item = observedItem(ticket).orElse(null);
        if (item == null) return Readiness.DENY;
        if (item.hasPickUpDelay()) return Readiness.WAIT;
        return inReach(item) ? Readiness.READY : Readiness.DENY;
    }
    public Report perform(Ticket ticket,long tick,BooleanSupplier current){
        if(used)throw new IllegalStateException("spent pickup");
        var denied=new Report(ticket,Outcome.DENIED);
        if(!ticket.live(tick) || !current.getAsBoolean() || inspect(ticket)!=Readiness.READY)return denied;
        var item=entity(ticket.source());
        var before=FabricWorld.inventory(actor);
        long revision=level.getLevelData().getGameTime();
        if(!current.getAsBoolean() || inspect(ticket)!=Readiness.READY)return denied;
        used=true;
        InventoryCarrier.pickUpItem(level,actor,actor,item);
        var after=FabricWorld.inventory(actor);
        var remaining=item.isRemoved()?Optional.<Drop>empty():Optional.of(FabricHarvest.describe(item));
        var change=new Change(ticket,tick,before,after,remaining);
        var live=level.getEntity(ticket.source().entity());
        if((item.isRemoved()?live!=null:live!=item) || !current.getAsBoolean() || !authorized(item) ||
            !actor.isAlive() || actor.isRemoved() || revision!=level.getLevelData().getGameTime())
            return new Report(ticket,Outcome.UNCERTAIN,Optional.of(change));
        return new cc.execution.custodyledger.Real().observe(change);
    }
}
