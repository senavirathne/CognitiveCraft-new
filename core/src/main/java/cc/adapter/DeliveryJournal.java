package cc.adapter;

import cc.contract.DeliveryProgress;
import cc.contract.DeliveryProgress.Continuation;
import cc.contract.DeliveryProgress.Demand;
import cc.contract.DeliveryProgress.Later;
import cc.contract.DeliveryProgress.LiveBoundary;
import cc.contract.DeliveryProgress.Recovered;
import cc.contract.Types.Phase;
import cc.contract.Types.Stage;
import cc.contract.Tasks.Grant;
import cc.contract.Tasks.Point;
import cc.contract.Types.Mode;
import cc.contract.Types.Scope;
import cc.execution.deposit.Contract.TransferOutcome;
import cc.execution.deposit.Contract.TransferReport;
import cc.execution.deposit.Contract.TransferTicket;
import cc.execution.harvest.Contract.Ticket;
import cc.execution.pickup.Contract.Outcome;
import cc.execution.pickup.Contract.Report;
import cc.platform.Lifecycle;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Framed by FileStore. Each entry holds only its own new fact. */
final class DeliveryJournal {
    private static final int VERSION = 1, LATER_VERSION = 2, LIVE_VERSION = 3;
    private static final byte DECLARE = 1, FIRST = 2, FOLLOWING = 3;
    static final byte LATER_PICKUP = 4, LATER_DEPOSIT = 5, LATER_RECEIPT = 6;
    private static final byte LIVE_DECLARE = 7;

    private DeliveryJournal(){}

    static byte[] declare(Demand demand,List<Stage> route) throws IOException {
        byte kind=route.isEmpty()?DECLARE:LIVE_DECLARE;
        return write(demand.run(), kind, out -> {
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
            if (kind==LIVE_DECLARE) FileStore.writeStages(out,route);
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

    static byte[] laterPickup(UUID run, cc.execution.pickup.Contract.Ticket pickup) throws IOException {
        return write(run, LATER_PICKUP, out -> {
            HarvestCodec.write(out, pickup.origin());
            writePickup(out, new Report(pickup, Outcome.ARMED));
        });
    }

    static byte[] laterDeposit(UUID run, TransferTicket ticket) throws IOException {
        return write(run, LATER_DEPOSIT, out -> {
            writePickup(out, ticket.pickup());
            DepositCodec.write(out, new TransferReport(ticket, TransferOutcome.ARMED));
        });
    }

    static byte[] laterReceipt(UUID run, TransferReport report) throws IOException {
        return write(run, LATER_RECEIPT, out -> DepositCodec.write(out, report));
    }

    private static void writePickup(DataOutputStream out, Report report) throws IOException {
        var ticket = report.ticket().origin().ticket();
        var pending = Lifecycle.transition(ticket.run(), ticket.trace(), Phase.PENDING, List.of(), 400, null);
        PickupCodec.write(out, Lifecycle.attach(pending, report));
    }

    static void writeRecovered(DataOutputStream out,Recovered result)throws IOException{
        FileStore.uuid(out,result.actor());
        out.writeLong(result.deadline());
        out.writeInt(result.requested());
        out.writeInt(result.confirmed());
        out.writeInt(result.receipts().size());
        for(var item:result.receipts())FileStore.uuid(out,item);
        if(result.live().isPresent()){
            var time=result.live().get();
            out.writeLong(time.observedTick());
            out.writeLong(time.settledTick());
        }
    }

    static Recovered readRecovered(DataInputStream in,boolean live)throws IOException{
        return readRecovered(in,live,false);
    }
    static Recovered readRecovered(DataInputStream in,boolean live,boolean learnedRecovery)throws IOException{
        var actor=FileStore.uuid(in);
        long deadline=in.readLong();
        int requested=in.readInt(),confirmed=in.readInt(),length=in.readInt();
        if(length<0 || length>in.available()/16)throw new IOException("recovered delivery receipts");
        var items=new ArrayList<UUID>(length);
        for(int i=0;i<length;i++)items.add(FileStore.uuid(in));
        var boundary=live?Optional.of(new LiveBoundary(in.readLong(),in.readLong())):Optional.<LiveBoundary>empty();
        return new Recovered(actor,deadline,requested,confirmed,items,boundary,learnedRecovery);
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
                case DECLARE, LIVE_DECLARE -> {
                    if (previous != null) throw new IOException("delivery already declared");
                    var demand = demand(in, event.run());
                    if (!demand.firstTicket().equals(crop)) throw new IOException("unbound delivery declaration");
                    var route=event.kind()==LIVE_DECLARE?FileStore.readStages(in):List.<Stage>of();
                    if (event.kind()==LIVE_DECLARE && route.isEmpty()) throw new IOException("empty live route");
                    yield new DeliveryProgress(demand, Optional.empty(), Optional.empty(), Optional.empty(), route);
                }
                case FIRST -> {
                    if (previous == null || previous.sequence() != 1 || armed == null)
                        throw new IOException("missing earlier delivery intent");
                    var report = DepositCodec.read(in, armed.pickup());
                    if (!report.ticket().equals(armed)) throw new IOException("wrong transfer receipt");
                    yield new DeliveryProgress(previous.demand(), Optional.of(report), Optional.empty(),
                        Optional.empty(), previous.route());
                }
                case FOLLOWING -> {
                    if (previous == null || previous.sequence() != 2)
                        throw new IOException("missing verified first receipt");
                    var reservation = new Continuation(previous.demand(), point(in), FileStore.uuid(in));
                    yield new DeliveryProgress(previous.demand(), previous.first(), Optional.of(reservation),
                        Optional.empty(), previous.route());
                }
                case LATER_PICKUP, LATER_DEPOSIT, LATER_RECEIPT -> advanceLater(in, event.kind(), previous);
                default -> throw new IOException("unknown delivery event");
            };
            if (in.available() != 0) throw new IOException("extra delivery data");
            return next;
        }
    }

    private static DeliveryProgress advanceLater(DataInputStream in, byte kind, DeliveryProgress previous)
            throws IOException {
        if (previous == null || previous.sequence() + 1 != kind)
            throw new IOException("missing preceding later custody position");

        var demand = previous.demand();
        var reservation = previous.following().orElseThrow();
        Later next;
        if (kind == LATER_PICKUP) {
            var origin = HarvestCodec.read(in, demand.scope(), demand.run(), demand.trace());
            var armed = PickupCodec.read(in, origin);
            if (armed == null || armed.outcome() != Outcome.ARMED)
                throw new IOException("missing later pickup arm");
            next = new Later(reservation, armed.ticket(), Optional.empty(), Optional.empty());
        } else {
            var active = previous.later().orElseThrow();
            if (kind == LATER_DEPOSIT) {
                var picked = PickupCodec.read(in, active.pickup().origin());
                var armed = DepositCodec.read(in, picked);
                if (armed.outcome() != TransferOutcome.ARMED)
                    throw new IOException("missing later deposit arm");
                next = new Later(reservation, active.pickup(), Optional.of(armed.ticket()), Optional.empty());
            } else {
                var report = DepositCodec.read(in, active.deposit().orElseThrow().pickup());
                next = new Later(reservation, active.pickup(), active.deposit(), Optional.of(report));
            }
        }
        return new DeliveryProgress(demand, previous.first(), previous.following(), Optional.of(next), previous.route());
    }

    static boolean matches(byte[] payload, DeliveryProgress saved, int position) throws IOException {
        byte[] original = switch (position) {
            case DECLARE -> declare(saved.demand(),saved.route());
            case FIRST -> receipt(saved.demand().run(), saved.first().orElseThrow());
            case FOLLOWING -> reserve(saved.following().orElseThrow());
            case LATER_PICKUP -> laterPickup(saved.demand().run(), saved.later().orElseThrow().pickup());
            case LATER_DEPOSIT -> laterDeposit(saved.demand().run(), saved.later().orElseThrow().deposit().orElseThrow());
            case LATER_RECEIPT -> laterReceipt(saved.demand().run(), saved.later().orElseThrow().receipt().orElseThrow());
            default -> throw new IOException("unknown delivery sequence");
        };
        return Arrays.equals(original, payload);
    }

    private record Header(byte kind, UUID run){}

    private static Header header(DataInputStream in) throws IOException {
        int version = in.readInt();
        byte kind = in.readByte();
        if (version != version(kind)) throw new UnsupportedOperationException("delivery event version");
        return new Header(kind, FileStore.uuid(in));
    }

    private static int version(byte kind){
        if(kind==LIVE_DECLARE)return LIVE_VERSION;
        return kind>=LATER_PICKUP?LATER_VERSION:VERSION;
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
            out.writeInt(version(kind));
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
