package cc.adapter;

import cc.contract.Tasks.Point;
import cc.contract.Types.Mode;
import cc.contract.Types.Scope;
import cc.execution.inventoryread.Contract;
import cc.execution.inventoryread.Contract.Result;
import cc.execution.inventoryread.Contract.Slot;
import cc.execution.inventoryread.Contract.SlotInfo;
import cc.execution.inventoryread.Contract.Slots;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;

import static cc.adapter.FileStore.uuid;

/** Only closed, scoped inventory observations use this codec. Native references never enter storage. */
final class InventoryCodec {
    private InventoryCodec() {}

    static void write(DataOutputStream out, Result result) throws IOException {
        var scope = result.scope();
        uuid(out, scope.world());
        uuid(out, scope.principal());
        uuid(out, scope.domain());
        uuid(out, result.run());
        out.writeLong(result.epoch());
        out.writeLong(result.generation());
        out.writeLong(result.tick());
        out.writeLong(result.deadline());
        uuid(out, result.actor());
        out.writeUTF(result.dimension());
        var destination = result.destination();
        out.writeInt(destination.x());
        out.writeInt(destination.y());
        out.writeInt(destination.z());
        out.writeUTF(result.item());
        out.writeUTF(result.pin());
        out.writeLong(result.revision());
        write(out, result.actorInventory());
        write(out, result.destinationInventory());
    }

    static Result read(DataInputStream in) throws IOException {
        var scope = new Scope(uuid(in), uuid(in), uuid(in), Mode.PRODUCTION);
        return new Result(scope, uuid(in), in.readLong(), in.readLong(), in.readLong(), in.readLong(),
            uuid(in), in.readUTF(), new Point(in.readInt(), in.readInt(), in.readInt()),
            in.readUTF(), in.readUTF(), in.readLong(),
            read(in, Contract.ACTOR_SLOTS), read(in, Contract.DESTINATION_SLOTS));
    }

    private static void write(DataOutputStream out, Slots inventory) throws IOException {
        for (var slot : inventory.ordered()) {
            out.writeUTF(slot.stack().item());
            out.writeInt(slot.stack().count());
            out.writeBoolean(slot.acceptsItem());
            out.writeInt(slot.stackLimit());
        }
    }

    private static Slots read(DataInputStream in, int size) throws IOException {
        var slots = new ArrayList<SlotInfo>(size);
        for (int index = 0; index < size; index++) {
            var item = new Slot(in.readUTF(), in.readInt());
            slots.add(new SlotInfo(item, in.readBoolean(), in.readInt()));
        }
        return new Slots(slots);
    }
}
