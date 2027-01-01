package cc;

import cc.contract.LearnedTrial;
import cc.execution.movement.BatchRoute;
import cc.execution.movement.Learned;
import cc.execution.targetlookup.Contract.Scan;
import cc.execution.deposit.BatchDeposit;
import cc.execution.deposit.LearnedDeposit;
import cc.contract.Ports.Player;
import cc.contract.Tasks;
import cc.contract.Types.*;
import java.util.function.BooleanSupplier;
import java.util.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

public final class FabricPlayer implements Player,cc.contract.Ports.EntityAccess,cc.contract.Ports.World, Learned.NativeWorld {
    private final UUID world;
    // Keyed by connection, because respawn replaces the ServerPlayer and hands it the same connection.
    private final Map<ServerGamePacketListenerImpl,PrincipalSource> players=new IdentityHashMap<>();
    private long epoch;
    App app;
    FabricPlayer(UUID world){this.world=world;}
    void join(ServerGamePacketListenerImpl connection){
        var source=new PrincipalSource(world,connection.getPlayer().getUUID(),++epoch,Host.SERVER);
        players.put(connection,source);
        app.connect(source);
    }
    void leave(ServerGamePacketListenerImpl connection){
        var source=players.remove(connection);
        if(source!=null)app.disconnect(source);
    }
    PrincipalSource who(ServerPlayer player){return player==null?null:players.get(player.connection);}
    public Optional<UUID> read(cc.contract.Ports.Query unused){return Optional.empty();}
    public Step<UUID> apply(cc.contract.Ports.Permit unused,UUID intent){
        throw new UnsupportedOperationException("no effect authority");
    }
    private Optional<cc.contract.Cells.Sample> sample(cc.contract.Tasks.Read query,boolean witness){
        var subject=query.subject();
        if(subject.world().equals(world))for(var entry:players.entrySet()){
            if(!entry.getValue().equals(subject))continue;
            var connection=entry.getKey();
            var current=connection.getPlayer();
            if(connection.isAcceptingMessages() && current.connection==connection &&
                current.getUUID().equals(subject.principal()))return FabricWorld.cell(current,query,witness);
        }
        return Optional.empty();
    }
    public Optional<cc.contract.Cells.Sample> cell(cc.contract.Tasks.Read query){return sample(query,false);}
    public Optional<cc.contract.Cells.Sample> witness(cc.contract.Tasks.Read query){return sample(query,true);}
    public Optional<cc.execution.targetlookup.Contract.Scan> sources(cc.contract.Tasks.Read query,boolean witness){
        var subject=query.subject();
        if(subject.world().equals(world))for(var entry:players.entrySet()){
            if(!entry.getValue().equals(subject))continue;
            var link=entry.getKey();
            var current=link.getPlayer();
            if(link.isAcceptingMessages() && current.connection==link &&
                current.getUUID().equals(subject.principal()))return FabricWorld.sources(current,query,witness);
        }
        return Optional.empty();
    }
    public Optional<cc.execution.harvest.Contract.Action> harvest(
            cc.execution.harvest.Contract.Ticket ticket,cc.contract.Cells.Sample sample){
        if(ticket.collecting())return Optional.empty();
        return bindHarvest(ticket,sample,null);
    }
    public Optional<cc.execution.harvest.Contract.Action> collectingHarvest(
            cc.execution.harvest.Contract.Ticket ticket,cc.contract.Cells.Sample sample,
            java.util.function.Consumer<cc.execution.pickup.Contract.Carrier> capture){
        if(!ticket.collecting() || capture==null)return Optional.empty();
        return bindHarvest(ticket,sample,capture);
    }
    private Optional<cc.execution.harvest.Contract.Action> bindHarvest(
            cc.execution.harvest.Contract.Ticket ticket,cc.contract.Cells.Sample sample,
            java.util.function.Consumer<cc.execution.pickup.Contract.Carrier> capture){
        var subject=sample.read().subject();
        if(subject.world().equals(world))for(var entry:players.entrySet()){
            if(!entry.getValue().equals(subject))continue;
            var link=entry.getKey();
            var current=link.getPlayer();
            return FabricHarvest.bind(current,ticket,sample,capture,()->subject.equals(players.get(link)) &&
                link.isAcceptingMessages() && link.getPlayer()==current && current.connection==link &&
                current.getUUID().equals(subject.principal()));
        }
        return Optional.empty();
    }
    public Optional<cc.execution.movement.Contract.Navigator> navigation(
            cc.execution.movement.Contract.Ticket ticket,cc.contract.Cells.Sample sample){
        var subject=sample.read().subject();
        if(subject.world().equals(world))for(var entry:players.entrySet()){
            if(!entry.getValue().equals(subject))continue;
            var link=entry.getKey();
            var current=link.getPlayer();
            return FabricMovement.bind(current,ticket,sample,()->subject.equals(players.get(link)) &&
                link.isAcceptingMessages() && link.getPlayer()==current && current.connection==link &&
                current.getUUID().equals(subject.principal()));
        }
        return Optional.empty();
    }
    @Override public Optional<Learned.Target> destinationApproach(Tasks.Read read) {
        var subject = read.subject();
        if (!subject.world().equals(world)) return Optional.empty();
        for (var entry : players.entrySet()) {
            if (!entry.getValue().equals(subject)) continue;
            var link = entry.getKey();
            var current = link.getPlayer();
            return FabricMovement.destinationApproach(current, read, () ->
                subject.equals(players.get(link)) && link.isAcceptingMessages() && link.getPlayer() == current
                    && current.connection == link && current.getUUID().equals(subject.principal()));
        }
        return Optional.empty();
    }

    @Override public int freshDropPickupDelayTicks() {
        return FabricPickup.FRESH_DROP_PICKUP_DELAY_TICKS;
    }

    @Override public Learned.PickupContact pickupContact(cc.execution.pickup.Contract.Carrier carrier,
                                                        cc.execution.pickup.Contract.Ticket ticket) {
        return world.equals(ticket.origin().ticket().grant().world()) && carrier instanceof FabricPickup nativePickup
            ? nativePickup.contact(ticket) : Learned.PickupContact.UNAVAILABLE;
    }

    @Override public Optional<Runnable> holdForConfirmedPickup(cc.execution.pickup.Contract.Carrier carrier,
                                                              long remaining, BooleanSupplier current) {
        return carrier instanceof FabricPickup pickup ? pickup.holdForConfirmedPickup(world, remaining, current)
            : Optional.empty();
    }

    @Override public Optional<BatchRoute.Evidence> batchEvidence(Tasks.Read read, Scan field) {
        return batchEvidence(read, field, false);
    }

    @Override public Optional<BatchRoute.Evidence> batchEvidence(Tasks.Read read, Scan field, boolean checkedStances) {
        var subject = read.subject();
        if (!subject.world().equals(world)) return Optional.empty();
        for (var entry : players.entrySet()) {
            if (!entry.getValue().equals(subject)) continue;
            var link = entry.getKey();
            var current = link.getPlayer();
            return FabricMovement.batchEvidence(current, read, field, checkedStances, () ->
                subject.equals(players.get(link)) && link.isAcceptingMessages() && link.getPlayer() == current
                    && current.connection == link && current.getUUID().equals(subject.principal()));
        }
        return Optional.empty();
    }

    @Override public Map<BatchRoute.Leg, BatchRoute.MotionEstimate> batchMotionEstimates(
            BatchRoute.Evidence evidence, Learned.Target destination) {
        var subject = evidence.field().request().subject();
        if (!subject.world().equals(world)) return Map.of();
        for (var entry : players.entrySet()) {
            if (!entry.getValue().equals(subject)) continue;
            var link = entry.getKey();
            var current = link.getPlayer();
            return FabricMovement.batchMotionEstimates(current, evidence, destination, () ->
                subject.equals(players.get(link)) && link.isAcceptingMessages() && link.getPlayer() == current
                    && current.connection == link && current.getUUID().equals(subject.principal()));
        }
        return Map.of();
    }

    @Override public Optional<cc.execution.movement.Contract.Navigator> learnedNavigation(
            Learned.Confirmation confirmed, long tick, BooleanSupplier currentClaim) {
        var subject = confirmed.intent().read().subject();
        if (!subject.world().equals(world)) return Optional.empty();
        for (var entry : players.entrySet()) {
            if (!entry.getValue().equals(subject)) continue;
            var link = entry.getKey();
            var current = link.getPlayer();
            return FabricMovement.bindLearned(current, confirmed, tick, () ->
                currentClaim.getAsBoolean() && subject.equals(players.get(link)) && link.isAcceptingMessages() && link.getPlayer() == current
                    && current.connection == link && current.getUUID().equals(subject.principal()));
        }
        return Optional.empty();
    }

    @Override public Optional<cc.execution.inventoryread.Contract.Result> afterTransfer(
            Tasks.Read read, String pin, BooleanSupplier currentRequest) {
        var subject = read.subject();
        if (!subject.world().equals(world)) return Optional.empty();
        for (var entry : players.entrySet()) {
            if (!entry.getValue().equals(subject)) continue;
            var link = entry.getKey();
            var current = link.getPlayer();
            return FabricInventoryRead.afterTransfer(current, read, pin, () ->
                currentRequest.getAsBoolean() && subject.equals(players.get(link)) && link.isAcceptingMessages()
                    && link.getPlayer() == current && current.connection == link && current.mayBuild()
                    && current.getUUID().equals(subject.principal()));
        }
        return Optional.empty();
    }

    @Override public Optional<LearnedTrial.Inventory> learnedInventory(
            Tasks.Read read, BooleanSupplier currentClaim) {
        var subject = read.subject();
        if (!subject.world().equals(world)) return Optional.empty();
        for (var entry : players.entrySet()) {
            if (!entry.getValue().equals(subject)) continue;
            var link = entry.getKey();
            var current = link.getPlayer();
            return FabricInventoryRead.learned(current, read, () ->
                currentClaim.getAsBoolean() && subject.equals(players.get(link)) && link.isAcceptingMessages()
                    && link.getPlayer() == current && current.connection == link
                    && current.getUUID().equals(subject.principal()));
        }
        return Optional.empty();
    }

    @Override public boolean supportsDelivery(Tasks.Grant grant) {
        return world.equals(grant.world()) && BuiltInRegistries.BLOCK.getKey(Blocks.WHEAT).toString().equals(grant.crop())
            && BuiltInRegistries.ITEM.getKey(Items.WHEAT).toString().equals(grant.item());
    }

    public cc.contract.Tasks.Observation observe(cc.contract.Tasks.Read query){
        var subject=query.subject();
        if(subject.world().equals(world))for(var entry:players.entrySet()){
            if(!entry.getValue().equals(subject))continue;
            var connection=entry.getKey();
            var current=connection.getPlayer();
            if(connection.isAcceptingMessages() && current.connection==connection
                && current.getUUID().equals(subject.principal()))
                return FabricWorld.observe(current,query);
        }
        return new cc.contract.Tasks.Blocked(query,cc.contract.Tasks.Blocker.ACCESS);
    }
    public Optional<cc.execution.inventoryread.Contract.Reference> inventory(
            cc.execution.inventoryread.Contract.Ticket ticket) {
        var subject = ticket.read().subject();
        if (!subject.world().equals(world)) return Optional.empty();
        for (var entry : players.entrySet()) {
            if (!entry.getValue().equals(subject)) continue;
            var link = entry.getKey();
            var current = link.getPlayer();
            return FabricInventoryRead.bind(current, ticket, () ->
                subject.equals(players.get(link)) && link.isAcceptingMessages() && link.getPlayer() == current &&
                current.connection == link && current.getUUID().equals(subject.principal()));
        }
        return Optional.empty();
    }

    @Override
    public Optional<cc.execution.deposit.Contract.Destination> bindDeposit(
            cc.execution.deposit.Contract.TransferTicket ticket, PrincipalSource subject) {
        return bindNativeDeposit(ticket, subject, (player, current) -> FabricDeposit.bind(player, ticket, current));
    }

    @Override public Optional<LearnedDeposit.Destination> bindLearnedDeposit(
            LearnedDeposit.Ticket ticket, PrincipalSource subject) {
        return bindNativeDeposit(ticket.transfer(), subject, (player, current) ->
            FabricDeposit.bindLearned(player, ticket, current));
    }

    @Override public Optional<BatchDeposit.Destination> bindBatchDeposit(
            BatchDeposit.Ticket ticket, PrincipalSource subject) {
        return bindNativeDeposit(ticket.transfer(), subject, (player, current) ->
            FabricDeposit.bindBatch(player, ticket, current));
    }

    private <T> Optional<T> bindNativeDeposit(cc.execution.deposit.Contract.TransferTicket ticket,
                                            PrincipalSource subject,
                                            java.util.function.BiFunction<ServerPlayer, BooleanSupplier, Optional<T>> bind) {
        var harvest = ticket.pickup().ticket().origin().ticket();
        if (!subject.world().equals(world) || !subject.world().equals(harvest.scope().world()) ||
            !subject.principal().equals(harvest.scope().principal()) || subject.epoch() != harvest.epoch())
            return Optional.empty();
        for (var entry : players.entrySet()) {
            if (!entry.getValue().equals(subject)) continue;
            var link = entry.getKey();
            var current = link.getPlayer();
            return bind.apply(current, () ->
                subject.equals(players.get(link)) && link.isAcceptingMessages() && link.getPlayer() == current &&
                current.connection == link && current.getUUID().equals(subject.principal()));
        }
        return Optional.empty();
    }

    public boolean canEnroll(PrincipalSource player,UUID villager){
        for(var entry:players.entrySet()){
            if(!entry.getValue().equals(player))continue;
            var connection=entry.getKey();
            var current=connection.getPlayer();
            return connection.isAcceptingMessages() && current.connection==connection
                && current.getUUID().equals(player.principal()) && FabricWorld.reachable(current,villager);
        }
        return false;
    }
    public boolean receive(PrincipalSource source,Envelope input){
        return source!=null&&app.receive(source,input);
    }
    public List<UUID> suggest(PrincipalSource source,boolean cancellable){
        return source==null?List.of():app.suggest(source,cancellable);
    }
    public void reply(PrincipalSource recipient,String message){
        players.forEach((connection,who)->{
            if(who.equals(recipient))connection.getPlayer().sendSystemMessage(Component.literal(message));
        });
    }
}
