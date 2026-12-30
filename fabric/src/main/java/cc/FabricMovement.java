package cc;

import java.util.*;
import java.util.function.BooleanSupplier;
import cc.contract.Cells;
import cc.execution.movement.Contract.*;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.pathfinder.Path;

/** Host-thread handle for one exact navigation. Never commandeer an unrelated path. */
final class FabricMovement implements Navigator {
    private final ServerPlayer player;
    private final Villager actor;
    private final BooleanSupplier connected;
    private final Cells.Sample sample;
    private final BlockPos target;
    private Path owned;
    private boolean stopped;

    private FabricMovement(ServerPlayer player,Villager actor,Cells.Sample sample,BooleanSupplier connected){
        this.player=player;this.actor=actor;this.sample=sample;this.connected=connected;
        var p=sample.point();
        target=new BlockPos(p.x(),p.y(),p.z());
    }
    static Optional<Navigator> bind(ServerPlayer player,Ticket ticket,Cells.Sample sample,BooleanSupplier connected){
        var g=ticket.grant();
        if(!ticket.matches(sample.read().context()) || !g.equals(sample.read().grant()) || !sample.source() ||
            !sample.point().equals(g.first()) || sample.revision()!=player.level().getLevelData().getGameTime() ||
            !(player.level().getEntity(g.actor()) instanceof Villager actor))return Optional.empty();
        var result=new FabricMovement(player,actor,sample,connected);
        return result.permitted()?Optional.of(result):Optional.empty();
    }
    public Position position(long tick){
        if(actor.level()!=player.level() || actor.isRemoved() || !actor.isAlive())throw new IllegalStateException();
        return new Position(tick,actor.getX(),actor.getY(),actor.getZ());
    }
    public boolean permitted(){
        if(!connected.getAsBoolean() || actor.isPassenger() || actor.isSleeping() ||
            player.level().getEntity(actor.getUUID())!=actor || actor.isLeashed() ||
            actor.distanceToSqr(target.getX()+.5,target.getY(),target.getZ()+.5)>64)return false;
        var current=FabricWorld.sources(player,sample.read(),true);
        if(current.isEmpty() || !Optional.of(sample.state()).equals(current.get().cells().get(sample.point())))return false;
        return stopped?isolated():owned==null || actor.getNavigation().getPath()==owned && allowed(owned);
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
    public boolean start(){
        var navigation=actor.getNavigation();
        if(owned!=null || !permitted() || !navigation.isDone() || !actor.onGround())return false;
        // Vanilla's bounded search uses the requested range plus an eight-block margin.
        var here=actor.blockPosition();
        for(int x=-16;x<=16;x+=16)for(int z=-16;z<=16;z+=16)
            if(!FabricWorld.loaded(player,here.offset(x,0,z)))return false;
        var path=navigation.createPath(target,0,8);
        if(path==null || !allowed(path) || !permitted())return false;
        owned=path;
        if(navigation.moveTo(path,.65) && navigation.getPath()==owned && allowed(owned))return true;
        // Once submitted, even a failed acknowledgement needs a single owned stop and a fence.
        throw new IllegalStateException("unconfirmed navigation");
    }
    public boolean following(){return owned!=null && !stopped && !actor.getNavigation().isDone();}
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
            actor.getNavigation().getPath()==null;
    }
}
