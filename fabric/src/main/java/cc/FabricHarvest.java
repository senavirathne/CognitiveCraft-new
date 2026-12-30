package cc;

import cc.contract.Cells;
import cc.execution.harvest.Contract.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** Observe the native drop call synchronously. Neither proximity nor a changed stack proves origin. */
final class FabricHarvest implements Action {
    private static final ThreadLocal<FabricHarvest> active=new ThreadLocal<>();
    private static final StackWalker walker=StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
    static {
        ServerEntityEvents.ENTITY_LOAD.register((entity,world)->{
            if(entity instanceof ItemEntity drop){
                var capture=active.get();
                if(capture!=null)capture.observe(world,drop);
            }
        });
    }
    private final Ticket ticket;
    private final ServerPlayer player;
    private final ServerLevel level;
    private final Villager actor;
    private final Cells.Sample sample;
    private final BlockPos pos;
    private final BooleanSupplier connected;
    private final java.util.function.Consumer<cc.execution.pickup.Contract.Carrier> capture;
    private final List<ItemEntity> seen=new ArrayList<>();
    private final List<Drop> drops=new ArrayList<>();
    private boolean ambiguous,used;

    private FabricHarvest(Ticket ticket,ServerPlayer player,Villager actor,Cells.Sample sample,
                          java.util.function.Consumer<cc.execution.pickup.Contract.Carrier> capture,
                          BooleanSupplier connected){
        this.capture=capture;
        this.ticket=ticket;this.player=player;level=player.level();this.actor=actor;
        this.sample=sample;this.connected=connected;
        var p=sample.point();
        pos=new BlockPos(p.x(),p.y(),p.z());
    }
    static Optional<Action> bind(ServerPlayer player,Ticket ticket,Cells.Sample sample,
            java.util.function.Consumer<cc.execution.pickup.Contract.Carrier> capture,BooleanSupplier connected){
        if(ticket.collecting()!=(capture!=null))return Optional.empty();
        var g=ticket.grant();
        if(!ticket.matches(sample.read().context()) || !g.equals(sample.read().grant()) ||
            !ticket.trace().equals(sample.read().context().predecessor()) || !sample.source() ||
            !g.first().equals(sample.point()) || !player.level().getServer().isSameThread() ||
            !(player.level().getEntity(g.actor()) instanceof Villager actor))return Optional.empty();
        var handle=new FabricHarvest(ticket,player,actor,sample,capture,connected);
        return handle.permitted()?Optional.of(handle):Optional.empty();
    }
    private boolean permitted(){
        if(!level.getServer().isSameThread() || !connected.getAsBoolean() || player.level()!=level ||
            sample.revision()!=level.getLevelData().getGameTime() || !player.mayBuild() ||
            level.getEntity(actor.getUUID())!=actor || actor.isSleeping() || actor.isPassenger() || actor.isLeashed() ||
            !actor.onGround() || !actor.getNavigation().isDone() || !FabricWorld.loaded(player,pos) ||
            !level.getGameRules().get(GameRules.MOB_GRIEFING) || !level.getGameRules().get(GameRules.BLOCK_DROPS) ||
            !player.mayInteract(level,pos) || !actor.mayInteract(level,pos) || !level.mayInteract(actor,pos) ||
            actor.distanceToSqr(pos.getX()+.5,pos.getY(),pos.getZ()+.5)>1.25*1.25)return false;
        var current=FabricWorld.sources(player,sample.read(),true);
        if(current.isEmpty() || !Optional.of(sample.state()).equals(current.get().cells().get(sample.point())))return false;
        var item=Identifier.tryParse(ticket.grant().item());
        if(item==null || BuiltInRegistries.ITEM.getOptional(item).filter(i->!i.getDefaultInstance().isEmpty()).isEmpty())
            return false;
        if(ticket.collecting() && !FabricPickup.eligible(level,actor,
            BuiltInRegistries.ITEM.getOptional(item).orElseThrow().getDefaultInstance()))return false;
        var block=level.getBlockState(pos);
        if(!(block.getBlock() instanceof CropBlock crop) || !crop.isMaxAge(block) || block.hasBlockEntity() ||
            !block.getFluidState().isEmpty() || !sample.state().equals(FabricWorld.state(block)))return false;
        var from=actor.blockPosition();
        if(!FabricWorld.loaded(player,new BlockPos(pos.getX(),from.getY(),from.getZ())) ||
            !FabricWorld.loaded(player,new BlockPos(from.getX(),from.getY(),pos.getZ())))return false;
        var ray=level.clip(new ClipContext(actor.getEyePosition(),Vec3.atCenterOf(pos),ClipContext.Block.COLLIDER,
            ClipContext.Fluid.NONE,actor));
        return ray.getType()==HitResult.Type.MISS || ray.getBlockPos().equals(pos);
    }
    // Only the direct native removal and loot path may own a spawn. A nested operation,
    // unrelated entity load or unknown call structure leaves the outcome unresolved.
    static final class Origin {
        private Origin(){}
        // Match the pinned game call sequence. A new host version must demonstrate its own origin path.
        static boolean direct(java.util.stream.Stream<StackWalker.StackFrame> frames){
            int next=0;
            for(var frame:frames.limit(64).toList()){
                var owner=frame.getDeclaringClass();
                var name=frame.getMethodName();
                if(next==0){
                    if(owner==FabricHarvest.class && name.equals("perform"))return false;
                    if(owner==ServerLevel.class && name.equals("addFreshEntity"))next++;
                    continue;
                }
                if(next==7)return owner==FabricHarvest.class && name.equals("perform");
                boolean match=switch(next++){
                    case 1,2 -> owner==Block.class && name.equals("popResource");
                    case 3 -> owner==Block.class && name.equals("lambda$dropResources$2");
                    case 4 -> name.equals("forEach") && (owner.getName().startsWith("java.util.") ||
                        owner.getName().startsWith("it.unimi.dsi.fastutil.objects."));
                    case 5 -> owner==Block.class && name.equals("dropResources");
                    case 6 -> owner==Level.class && name.equals("destroyBlock");
                    default -> false;
                };
                if(!match)return false;
            }
            return false;
        }
    }
    static Drop describe(ItemEntity entity){
        var stack=entity.getItem();
        if(stack.isEmpty() || !ItemStack.isSameItemSameComponents(stack,stack.getItem().getDefaultInstance()))
            throw new IllegalStateException("unexpected item");
        return new Drop(entity.getUUID(),BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(),stack.getCount());
    }
    private void observe(ServerLevel world,ItemEntity item){
        if(world!=level || seen.size()>=64 || !walker.walk(Origin::direct) || !pos.equals(item.blockPosition()) ||
            item.getAge()!=0 || item.getOwner()!=null || item.isRemoved()){ambiguous=true;return;}
        try{
            drops.add(describe(item));seen.add(item);
        }catch(RuntimeException unrecognized){ambiguous=true;}
    }
    public Report perform(){
        if(used)throw new IllegalStateException("spent harvest handle");
        used=true;
        if(active.get()!=null || !permitted())return new Report(ticket,Outcome.DENIED);
        boolean removed=false;
        active.set(this);
        try{
            removed=level.destroyBlock(pos,true,actor,Block.UPDATE_LIMIT);
        }catch(RuntimeException interrupted){ambiguous=true;}
        finally{active.remove();}
        if(!FabricWorld.loaded(player,pos))return new Report(ticket,Outcome.UNCERTAIN);
        var after=level.getBlockState(pos);
        var change=new Change(ticket,sample.read().context().tick(),sample.revision(),sample.state(),
            FabricWorld.state(after),drops);
        boolean proven=removed && !ambiguous && after.isAir() && change.units()>0 && connected.getAsBoolean() &&
            level.getEntity(actor.getUUID())==actor && actor.isAlive() && !actor.isRemoved() &&
            level.getLevelData().getGameTime()==sample.revision();
        for(int i=0;i<seen.size();i++){
            var item=seen.get(i);
            if(item.isRemoved() || level.getEntity(item.getUUID())!=item ||
                !drops.get(i).equals(describe(item)))proven=false;
        }
        var result=new Report(ticket,proven?Outcome.HARVESTED:Outcome.UNCERTAIN,Optional.of(change));
        if(proven && capture!=null)capture.accept(new FabricPickup(player,actor,result,seen,connected));
        return result;
    }
}
