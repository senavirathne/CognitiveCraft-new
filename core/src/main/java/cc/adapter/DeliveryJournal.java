package cc.adapter;

import cc.contract.DeliveryProgress;
import cc.contract.DeliveryProgress.Continuation;
import cc.contract.DeliveryProgress.Demand;
import cc.contract.Tasks.Grant;
import cc.contract.Tasks.Point;
import cc.contract.Types.Mode;
import cc.contract.Types.Scope;
import cc.execution.deposit.Contract.TransferReport;
import cc.execution.deposit.Contract.TransferTicket;
import cc.execution.harvest.Contract.Ticket;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;

/** Framed by FileStore. Each entry holds only its own new fact. */
final class DeliveryJournal {
    private static final int VERSION = 1;
    private static final byte DECLARE = 1, FIRST = 2, FOLLOWING = 3;

    private DeliveryJournal(){}

    static byte[] declare(Demand demand) throws IOException {
        return write(demand.run(), DECLARE, out -> {
            var scope = demand.scope();
            FileStore.uuid(out, scope.world());
            FileStore.uuid(out, scope.principal());
            FileStore.uuid(out, scope.domain());
            FileStore.uuid(out, demand.trace());
            out.writeLong(demand.epoch());
            out.writeLong(demand.generation());
            out.writeLong(demand.deadline());
            writeGrant(out, demand.grant());
            out.writeUTF(demand.pin());
            out.writeInt(demand.quantity());
        });
    }

    static byte[] receipt(UUID run, TransferReport report) throws IOException {
        return write(run, FIRST, out -> DepositCodec.write(out, report));
    }

    static byte[] reserve(Continuation next) throws IOException {
        return write(next.demand().run(), FOLLOWING, out -> {
            point(out, next.source());
            FileStore.uuid(out, next.operation());
        });
    }

    static UUID run(byte[] payload) throws IOException {
        try (var in = stream(payload)) {
            return header(in).run();
        }
    }

    static DeliveryProgress advance(byte[] payload, DeliveryProgress previous, Ticket crop, TransferTicket armed)
            throws IOException {
        try (var in = stream(payload)) {
            var event = header(in);
            var next = switch (event.kind()) {
                case DECLARE -> {
                    if (previous != null) throw new IOException("delivery already declared");
                    var demand = demand(in, event.run());
                    if (!demand.firstTicket().equals(crop)) throw new IOException("unbound delivery declaration");
                    yield new DeliveryProgress(demand, Optional.empty(), Optional.empty());
                }
                case FIRST -> {
                    if (previous == null || previous.sequence() != 1 || armed == null)
                        throw new IOException("missing earlier delivery intent");
                    var report = DepositCodec.read(in, armed.pickup());
                    if (!report.ticket().equals(armed)) throw new IOException("wrong transfer receipt");
                    yield new DeliveryProgress(previous.demand(), Optional.of(report), Optional.empty());
                }
                case FOLLOWING -> {
                    if (previous == null || previous.sequence() != 2)
                        throw new IOException("missing verified first receipt");
                    var reservation = new Continuation(previous.demand(), point(in), FileStore.uuid(in));
                    yield new DeliveryProgress(previous.demand(), previous.first(), Optional.of(reservation));
                }
                default -> throw new IOException("unknown delivery event");
            };
            if (in.available() != 0) throw new IOException("extra delivery data");
            return next;
        }
    }

    static boolean matches(byte[] payload, DeliveryProgress saved, int position) throws IOException {
        byte[] original = switch (position) {
            case DECLARE -> declare(saved.demand());
            case FIRST -> receipt(saved.demand().run(), saved.first().orElseThrow());
            case FOLLOWING -> reserve(saved.following().orElseThrow());
            default -> throw new IOException("unknown delivery sequence");
        };
        return Arrays.equals(original, payload);
    }

    private record Header(byte kind, UUID run){}

    private static Header header(DataInputStream in) throws IOException {
        if (in.readInt() != VERSION) throw new UnsupportedOperationException("delivery event version");
        return new Header(in.readByte(), FileStore.uuid(in));
    }

    private static Demand demand(DataInputStream in, UUID run) throws IOException {
        var scope = new Scope(FileStore.uuid(in), FileStore.uuid(in), FileStore.uuid(in), Mode.PRODUCTION);
        var trace = FileStore.uuid(in);
        long epoch = in.readLong(), generation = in.readLong(), deadline = in.readLong();
        var grant = readGrant(in, scope);
        return new Demand(scope, run, trace, epoch, generation, deadline, grant, in.readUTF(), in.readInt());
    }

    private static void writeGrant(DataOutputStream out, Grant grant) throws IOException {
        FileStore.uuid(out, grant.actor());
        for (String id : new String[]{grant.dimension(), grant.key(), grant.crop(), grant.item(), grant.source()})
            out.writeUTF(id);
        point(out, grant.first());
        out.writeInt(grant.width());
        out.writeInt(grant.depth());
        out.writeUTF(grant.destination());
        point(out, grant.target());
    }

    private static Grant readGrant(DataInputStream in, Scope scope) throws IOException {
        return new Grant(scope.world(), scope.principal(), FileStore.uuid(in),
            in.readUTF(), in.readUTF(), in.readUTF(), in.readUTF(), in.readUTF(), point(in),
            in.readInt(), in.readInt(), in.readUTF(), point(in));
    }

    private static void point(DataOutputStream out, Point point) throws IOException {
        out.writeInt(point.x());
        out.writeInt(point.y());
        out.writeInt(point.z());
    }

    private static Point point(DataInputStream in) throws IOException {
        return new Point(in.readInt(), in.readInt(), in.readInt());
    }

    @FunctionalInterface private interface Payload { void write(DataOutputStream out) throws IOException; }

    private static byte[] write(UUID run, byte kind, Payload payload) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(VERSION);
            out.writeByte(kind);
            FileStore.uuid(out, run);
            payload.write(out);
        }
        return bytes.toByteArray();
    }

    private static DataInputStream stream(byte[] payload){
        return new DataInputStream(new ByteArrayInputStream(payload));
    }
}
