package cc;

import java.util.*;
import cc.contract.Cells;
import cc.execution.targetlookup.Contract.Scan;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import cc.contract.Tasks.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.npc.villager.Villager;

final class FabricWorld {
    private FabricWorld(){}
    // Called on the server thread. Looking up a UUID never loads a chunk.
    static boolean reachable(ServerPlayer player,UUID id){
        var level=player.level();
        return player.isAlive() && !player.isSpectator() && !player.isRemoved()
            && level.getEntity(id) instanceof Villager villager && villager.getUUID().equals(id)
            && villager.level()==level && villager.isAlive() && !villager.isRemoved() && !villager.isBaby()
            && player.isWithinEntityInteractionRange(villager,0.0)
            && player.mayInteract(level,villager.blockPosition()) && player.hasLineOfSight(villager);
    }

    // Validate every address without a chunk load. Never open a menu or generate loot.
    static boolean loaded(ServerPlayer player,BlockPos pos){
        var level=player.level();
        return level.isInWorldBounds(pos) && level.getWorldBorder().isWithinBounds(pos)
            && level.getChunkSource().hasChunk(pos.getX()>>4,pos.getZ()>>4);
    }
    static int space(Container inventory,ItemStack item){
        int capacity=0;
        for(int i=0;i<inventory.getContainerSize();i++){
            if(!inventory.canPlaceItem(i,item))continue;
            var stack=inventory.getItem(i);
            if(stack.isEmpty() || ItemStack.isSameItemSameComponents(stack,item))
                capacity+=Math.max(0,inventory.getMaxStackSize(item)-stack.getCount());
        }
        return capacity;
    }
    static cc.execution.inventoryread.Contract.Stock inventory(Villager actor){
        var inventory=actor.getInventory();
        if(inventory.getContainerSize()>64)throw new IllegalStateException("unbounded inventory");
        var slots=new ArrayList<cc.execution.inventoryread.Contract.Slot>();
        for(int i=0;i<inventory.getContainerSize();i++){
            var item=inventory.getItem(i);
            if(item.isEmpty())slots.add(new cc.execution.inventoryread.Contract.Slot("",0));
            else{
                if(!ItemStack.isSameItemSameComponents(item,item.getItem().getDefaultInstance()))
                    throw new IllegalStateException("unsupported components");
                slots.add(new cc.execution.inventoryread.Contract.Slot(
                    BuiltInRegistries.ITEM.getKey(item.getItem()).toString(),item.getCount()));
            }
        }
        return new cc.execution.inventoryread.Contract.Stock(actor.getUUID(),slots);
    }
    private static int distance(Villager actor,BlockPos at){
        return (int)Math.ceil(actor.distanceToSqr(at.getX()+.5,at.getY()+.5,at.getZ()+.5));
    }
    private static <T extends Comparable<T>> String value(BlockState state,Property<T> key){
        return key.getName(state.getValue(key));
    }
    // Recheck the session at each port. A missing chunk, claim or permission is never an implicit load.
    static Optional<Cells.Sample> cell(ServerPlayer player,Read query,boolean witness){
        var g=query.grant();
        var level=player.level();
        var at=g.target();
        var pos=new BlockPos(at.x(),at.y(),at.z());
        if(!level.getServer().isSameThread() || !player.isAlive() || player.isSpectator() || player.isRemoved()
            || !player.getUUID().equals(g.principal()) || !level.dimension().identifier().toString().equals(g.dimension())
            || !(level.getEntity(g.actor()) instanceof Villager actor) || actor.level()!=level ||
            !actor.isAlive() || actor.isRemoved() || actor.isBaby() || actor.isNoAi() ||
            !loaded(player,actor.blockPosition()) || !player.mayInteract(level,actor.blockPosition()) ||
            !loaded(player,pos) || !player.mayInteract(level,pos))return Optional.empty();
        var chunk=level.getChunkSource().getChunkNow(pos.getX()>>4,pos.getZ()>>4);
        if(chunk==null)return Optional.empty();
        // Independent native paths. Never access block entity payloads.
        var block=witness?chunk.getBlockState(pos):level.getBlockState(pos);
        return Optional.of(new Cells.Sample(query,level.getLevelData().getGameTime(),g.dimension(),at,state(block)));
    }
    static Cells.State state(BlockState block){
        var properties=new TreeMap<String,String>();
        for(var key:block.getProperties())properties.put(key.getName(),value(block,key));
        return new Cells.State(BuiltInRegistries.BLOCK.getKey(block.getBlock()).toString(),properties);
    }
    static Optional<Scan> sources(ServerPlayer player,Read query,boolean witness){
        var g=query.grant();
        var level=player.level();
        if(!level.getServer().isSameThread() || !player.isAlive() || player.isSpectator() || player.isRemoved()
            || !player.getUUID().equals(g.principal()) || !level.dimension().identifier().toString().equals(g.dimension())
            || !(level.getEntity(g.actor()) instanceof Villager actor) || actor.level()!=level ||
            !actor.isAlive() || actor.isRemoved() || actor.isBaby() || actor.isNoAi() ||
            !loaded(player,actor.blockPosition()) || !player.mayInteract(level,actor.blockPosition()))
            return Optional.empty();
        var id=Identifier.tryParse(g.crop());
        if(id==null || !(BuiltInRegistries.BLOCK.getOptional(id).orElse(null) instanceof CropBlock crop))
            return Optional.empty();
        var first=g.first();
        var positions=new ArrayList<BlockPos>();
        // Check the entire address set before reading a single crop. Never acquire a chunk ticket.
        for(int dx=0;dx<g.width();dx++)for(int dz=0;dz<g.depth();dz++){
            var at=new BlockPos(first.x()+dx,first.y(),first.z()+dz);
            if(!loaded(player,at) || !player.mayInteract(level,at))return Optional.empty();
            positions.add(at);
        }
        var cells=new HashMap<Point,Optional<Cells.State>>();
        for(var at:positions){
            var chunk=level.getChunkSource().getChunkNow(at.getX()>>4,at.getZ()>>4);
            if(chunk==null)return Optional.empty();
            var block=witness?chunk.getBlockState(at):level.getBlockState(at);
            var match=block.is(crop) && crop.isMaxAge(block);
            cells.put(new Point(at.getX(),at.getY(),at.getZ()),match?Optional.of(state(block)):Optional.empty());
        }
        return Optional.of(new Scan(query,level.getLevelData().getGameTime(),actor.getX(),actor.getY(),actor.getZ(),cells));
    }
    static Observation observe(ServerPlayer player,Read query){
        var g=query.grant();
        var level=player.level();
        if(!level.getServer().isSameThread() || !player.isAlive() || player.isSpectator() || player.isRemoved()
            || !player.getUUID().equals(g.principal()) || !level.dimension().identifier().toString().equals(g.dimension()))
            return new Blocked(query,Blocker.ACCESS);
        if(!(level.getEntity(g.actor()) instanceof Villager actor) || actor.level()!=level ||
            !actor.isAlive() || actor.isRemoved() || actor.isBaby() || actor.isNoAi())
            return new Blocked(query,Blocker.ACTOR);
        if(!loaded(player,actor.blockPosition()) || !player.mayInteract(level,actor.blockPosition()))
            return new Blocked(query,Blocker.ACCESS);
        var destination=g.target();
        var target=new BlockPos(destination.x(),destination.y(),destination.z());
        if(!loaded(player,target))return new Blocked(query,Blocker.TARGET);
        if(!player.mayInteract(level,target))return new Blocked(query,Blocker.ACCESS);
        var first=g.first();
        var start=new BlockPos(first.x(),first.y(),first.z());
        for(int i=0;i<g.width();i++)for(int j=0;j<g.depth();j++){
            var pos=start.offset(i,0,j);
            if(!loaded(player,pos))return new Blocked(query,Blocker.TARGET);
            if(!player.mayInteract(level,pos))return new Blocked(query,Blocker.ACCESS);
        }
        var id=Identifier.tryParse(g.item());
        var item=id==null?null:BuiltInRegistries.ITEM.getOptional(id).orElse(null);
        var cropId=Identifier.tryParse(g.crop());
        var plant=cropId==null?null:BuiltInRegistries.BLOCK.getOptional(cropId).orElse(null);
        if(item==null || !(plant instanceof CropBlock crop) || item.getDefaultInstance().isEmpty())
            return new Blocked(query,Blocker.TARGET);
        var state=level.getBlockState(target);
        if(!(state.getBlock() instanceof ChestBlock) || state.getValue(ChestBlock.TYPE)!=ChestType.SINGLE ||
            !(level.getBlockEntity(target) instanceof ChestBlockEntity chest) ||
            chest.isRemoved() || chest.isLocked() || chest.getLootTable()!=null)
            return new Blocked(query,Blocker.TARGET);
        if(ChestBlock.isChestBlockedAt(level,target))return new Blocked(query,Blocker.REACH);
        int mature=0,nearest=Integer.MAX_VALUE;
        for(int i=0;i<g.width();i++)for(int j=0;j<g.depth();j++){
            var pos=start.offset(i,0,j);
            var candidate=level.getBlockState(pos);
            if(candidate.is(crop) && crop.isMaxAge(candidate)){
                mature++;
                nearest=Math.min(nearest,distance(actor,pos));
            }
        }
        var stack=item.getDefaultInstance();
        return new Facts(query,level.getLevelData().getGameTime(),query.context().tick(),mature,
            space(chest,stack),space(actor.getInventory(),stack),nearest,distance(actor,target));
    }
}
