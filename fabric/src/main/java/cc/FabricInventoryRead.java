package cc;

import cc.contract.LearnedTrial;
import cc.contract.Tasks;
import cc.execution.inventoryread.Contract;
import cc.execution.inventoryread.Contract.Reference;
import cc.execution.inventoryread.Contract.Slot;
import cc.execution.inventoryread.Contract.SlotInfo;
import cc.execution.inventoryread.Contract.Slots;
import cc.execution.inventoryread.Contract.Ticket;
import cc.execution.inventoryread.Contract.View;
import java.util.ArrayList;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;

final class FabricInventoryRead {
    private FabricInventoryRead() {}

    private record Loaded(Villager actor, Container carried, ChestBlockEntity chest) {
        boolean sameObjects(Loaded other) {
            return actor == other.actor && carried == other.carried && chest == other.chest;
        }
    }

    static Optional<Reference> bind(ServerPlayer player, Ticket ticket, BooleanSupplier connected) {
        var level = player.level();
        var loaded = locate(player, ticket.read(), connected);
        if (loaded.isEmpty()) return Optional.empty();

        var id = Identifier.tryParse(ticket.read().grant().item());
        var item = id == null ? null : BuiltInRegistries.ITEM.getOptional(id).orElse(null);
        if (item == null) return Optional.empty();
        var requested = item.getDefaultInstance();
        if (requested.isEmpty()) return Optional.empty();
        var original = loaded.get();
        var tick = level.getServer().getTickCount();
        var revision = level.getLevelData().getGameTime();
        return sample(ticket, original, requested, revision).map(before -> () -> {
            if (!level.getServer().isSameThread() || player.level() != level ||
                level.getServer().getTickCount() != tick ||
                level.getLevelData().getGameTime() != revision)
                return Optional.empty();
            return locate(player, ticket.read(), connected).filter(original::sameObjects)
                .flatMap(current -> sample(ticket, current, requested, revision)).filter(before::equals);
        });
    }

    static Optional<LearnedTrial.Inventory> learned(ServerPlayer player, Tasks.Read read, BooleanSupplier current) {
        var level = player.level();
        var selected = locate(player, read, current).orElse(null);
        if (selected == null) return Optional.empty();
        long revision = level.getLevelData().getGameTime();
        var before = FabricWorld.inventory(selected.actor());
        return locate(player, read, current).filter(selected::sameObjects)
            .filter(again -> revision == level.getLevelData().getGameTime()
                && before.equals(FabricWorld.inventory(again.actor())))
            .map(again -> new LearnedTrial.Inventory(before, revision, true));
    }

    static Optional<Contract.Result> afterTransfer(ServerPlayer player, Tasks.Read read,
                                                       String pin, BooleanSupplier current) {
        var first = locate(player, read, current).orElse(null);
        if (first == null || !idle(first.actor())) return Optional.empty();
        var level = player.level();
        long revision = level.getLevelData().getGameTime();
        var id = Identifier.tryParse(read.grant().item());
        var item = id == null ? null : BuiltInRegistries.ITEM.getOptional(id).orElse(null);
        if (item == null) return Optional.empty();
        var requested = item.getDefaultInstance();
        var stock = slots(first.carried(), requested, Contract.ACTOR_SLOTS);
        var chest = slots(first.chest(), requested, Contract.DESTINATION_SLOTS);
        if (stock.isEmpty() || chest.isEmpty()
            || locate(player, read, current).filter(first::sameObjects).isEmpty() || !idle(first.actor())
            || !stock.equals(slots(first.carried(), requested, Contract.ACTOR_SLOTS))
            || !chest.equals(slots(first.chest(), requested, Contract.DESTINATION_SLOTS))
            || player.level() != level || level.getLevelData().getGameTime() != revision
            || !current.getAsBoolean()) return Optional.empty();
        var ctx = read.context();
        var grant = read.grant();
        return Optional.of(new Contract.Result(ctx.scope(), ctx.run(), ctx.epoch(), ctx.generation(),
            ctx.tick(), ctx.deadline(), grant.actor(), grant.dimension(), grant.target(), grant.item(),
            pin, revision, stock.get(), chest.get()));
    }

    private static boolean idle(Villager actor) {
        return actor.onGround() && !actor.isSleeping() && !actor.isPassenger() && !actor.isLeashed()
            && actor.getDeltaMovement().horizontalDistanceSqr() == 0 && actor.getNavigation().isDone()
            && !actor.getBrain().hasMemoryValue(net.minecraft.world.entity.ai.memory.MemoryModuleType.PATH);
    }

    private static Optional<Loaded> locate(ServerPlayer player, Tasks.Read read, BooleanSupplier connected) {
        var level = player.level();
        var grant = read.grant();
        if (!level.getServer().isSameThread() || !connected.getAsBoolean() ||
            !player.isAlive() || player.isRemoved() || player.isSpectator() ||
            !player.getUUID().equals(grant.principal()) ||
            !level.dimension().identifier().toString().equals(grant.dimension()))
            return Optional.empty();

        if (!(level.getEntity(grant.actor()) instanceof Villager actor) || actor.level() != level ||
            !actor.getUUID().equals(grant.actor()) || !actor.isAlive() || actor.isRemoved() ||
            actor.isBaby() || actor.isNoAi() ||
            !FabricWorld.loaded(player, actor.blockPosition()) ||
            !player.mayInteract(level, actor.blockPosition()))
            return Optional.empty();

        var at = grant.target();
        var pos = new BlockPos(at.x(), at.y(), at.z());
        if (!FabricWorld.loaded(player, pos) || !player.mayInteract(level, pos)) return Optional.empty();
        return loadedChest(player, pos).map(chest -> new Loaded(actor, actor.getInventory(), chest));
    }

    static Optional<ChestBlockEntity> loadedChest(ServerPlayer player, BlockPos pos) {
        var level = player.level();
        if (!level.getServer().isSameThread() || !FabricWorld.loaded(player, pos))
            return Optional.empty();
        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) return Optional.empty();
        var state = chunk.getBlockState(pos);
        // Even CHECK can promote pending block entity data. Only inspect an existing live object.
        if (!(state.getBlock() instanceof ChestBlock) || state.getValue(ChestBlock.TYPE) != ChestType.SINGLE ||
            !(chunk.getBlockEntities().get(pos) instanceof ChestBlockEntity chest) ||
            chest.getLevel() != level || !chest.getBlockPos().equals(pos) ||
            chest.isRemoved() || chest.isLocked() ||
            chest.getLootTable() != null || ChestBlock.isChestBlockedAt(level, pos))
            return Optional.empty();

        return Optional.of(chest);
    }

    private static Optional<View> sample(Ticket ticket, Loaded loaded, ItemStack requested, long revision) {
        var actor = slots(loaded.carried(), requested, Contract.ACTOR_SLOTS);
        if (actor.isEmpty()) return Optional.empty();
        return slots(loaded.chest(), requested, Contract.DESTINATION_SLOTS)
            .map(destination -> new View(ticket, revision, actor.get(), destination));
    }

    static Optional<Slots> slots(Container inventory, ItemStack requested, int size) {
        var limit = inventory.getMaxStackSize(requested);
        if (inventory.getContainerSize() != size || limit < 0 || limit > 99)
            return Optional.empty();
        var slots = new ArrayList<SlotInfo>(size);
        for (int index = 0; index < size; index++) {
            var item = inventory.getItem(index);
            var slot = new Slot("", 0);
            if (!item.isEmpty()) {
                if (item.getCount() > 99 ||
                    !ItemStack.isSameItemSameComponents(item, item.getItem().getDefaultInstance()))
                    return Optional.empty();
                slot = new Slot(BuiltInRegistries.ITEM.getKey(item.getItem()).toString(), item.getCount());
            }
            slots.add(new SlotInfo(slot, inventory.canPlaceItem(index, requested), limit));
        }
        return Optional.of(new Slots(slots));
    }
}
