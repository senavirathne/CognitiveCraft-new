package cc.adapter;

import cc.contract.Cells;
import cc.contract.LearnedTrial;
import cc.contract.LearnedExecution;
import cc.contract.Learning;
import cc.contract.Outcomes.Reason;
import cc.contract.Tasks;
import cc.contract.Types.*;
import cc.execution.movement.Learned;
import cc.execution.movement.BatchRoute;
import cc.execution.deposit.BatchDeposit;
import cc.execution.deposit.Contract.TransferChange;
import cc.execution.deposit.Contract.TransferOutcome;
import cc.execution.inventoryread.Contract.Slot;
import cc.execution.inventoryread.Contract.SlotInfo;
import cc.execution.inventoryread.Contract.Slots;
import cc.execution.movement.Contract.Outcome;
import cc.execution.movement.Contract.Position;
import cc.research.generationrequest.Contract.Fact;
import cc.research.generationrequest.Contract.Operation;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

/** New frames retain exact ordered evidence. Older receipt codecs retain their existing forms. */
final class LearnedTrialJournal {
    private static final int VERSION = 1;
    private static final int SINGLE_RETURN_VERSION = 2;

    private static final int FOLDED_READ_REPORT = 10;
    private static final int CHECKED_STANCE_ARM = 11;

    private LearnedTrialJournal() {}

    sealed interface Step permits BindPair, Arm, Report, Condition {
        long position();
    }

    record BindPair(BatchRoute.PairedTrip value) implements Step {
        @Override public long position() { return value.position(); }
    }

    record Arm(LearnedTrial.Action value) implements Step {
        @Override public long position() { return value.position(); }
    }

    record Report(LearnedTrial.Result value) implements Step {
        @Override public long position() { return value.position(); }
    }

    record Condition(LearnedTrial.Condition value) implements Step {
        @Override public long position() { return value.position(); }
    }

    static UUID run(byte[] value) throws IOException {
        try (var in = new DataInputStream(new ByteArrayInputStream(value))) {
            return readRun(in);
        }
    }

    private static UUID readRun(DataInputStream in) throws IOException {
        if (in.readInt() != VERSION) throw new UnsupportedOperationException("learned operation version");
        return uuid(in);
    }

    static byte[] encode(LearnedExecution execution, Step step) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(VERSION);
            uuid(out, execution.request().run());
            uuid(out, execution.lease());
            switch (step) {
                case BindPair pair -> {
                    out.writeByte(7);
                    writePair(out, pair.value());
                }
                case Arm arm -> {
                    var move = arm.value().motion().orElse(null);
                    int part = 1;
                    if (move != null && move.effectReach()) {
                        if (move.target().pickupStance().isPresent()) part = CHECKED_STANCE_ARM;
                        else if (move.target().adjacentCrop().isPresent()) part = 8;
                        else if (move.sourceBraking()) part = 6;
                        else part = move.target().purpose() == Learned.Purpose.SOURCE ? 5 : 4;
                    }
                    out.writeByte(part);
                    writeAction(out, arm.value());
                }
                case Report report -> {
                    var result = report.value();
                    out.writeByte(result.foldsReadGuard() ? FOLDED_READ_REPORT : 2);
                    uuid(out, result.action().identity());
                    out.writeLong(result.observed());
                    writeEvidence(out, result.evidence());
                }
                case Condition condition -> {
                    out.writeByte(sharedFact(condition.value().fact()) ? 9 : 3);
                    writeCondition(out, condition.value());
                }
            }
        }
        return bytes.toByteArray();
    }

    static Step decode(byte[] bytes, LearnedTrial state) throws IOException {
        var execution = state.execution();
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (!readRun(in).equals(execution.request().run()) || !uuid(in).equals(execution.lease())) {
                throw new IOException("foreign learned operation");
            }
            int part = in.readUnsignedByte();
            var result = switch (part) {
                case 1, 4, 5, 6, 8, CHECKED_STANCE_ARM -> new Arm(readAction(in, execution, part));
                case 2, FOLDED_READ_REPORT -> {
                    var pending = state.pending().orElseThrow(() -> new IOException("unarmed learned report"));
                    if (!uuid(in).equals(pending.identity())) throw new IOException("unrelated learned report");
                    long observed = in.readLong();
                    yield new Report(new LearnedTrial.Result(pending, observed, readEvidence(in, state, pending),
                        part == FOLDED_READ_REPORT));
                }
                case 3, 9 -> new Condition(readCondition(in, execution, part == 9));
                case 7 -> new BindPair(readPair(in, execution));
                default -> throw new IOException("unknown learned operation");
            };
            if (in.read() != -1) throw new IOException("trailing learned operation");
            return result;
        }
    }

    static UUID singleReturnRun(byte[] bytes) throws IOException {
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            return readSingleReturnRun(in);
        }
    }

    private static UUID readSingleReturnRun(DataInputStream in) throws IOException {
        if (in.readInt() != SINGLE_RETURN_VERSION) throw new IOException("single-return route version");
        return uuid(in);
    }

    static byte[] encodeSingleReturn(LearnedExecution execution, BatchRoute.SingleReturn route) throws IOException {
        if (!singleReturnScope(execution, route)) throw new IOException("foreign single-return declaration");
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(SINGLE_RETURN_VERSION);
            uuid(out, execution.request().run());
            uuid(out, execution.lease());
            out.writeUTF(execution.responseDigest());
            var origin = route.origin();
            out.writeLong(origin.tick());
            writeRead(out, route.request());
            out.writeDouble(origin.x());
            out.writeDouble(origin.y());
            out.writeDouble(origin.z());
            var plan = route.plan();
            out.writeInt(plan.sources().size());
            for (var source : plan.sources()) {
                out.writeByte(source.pickupStance().isPresent() ? 2 : source.adjacentCrop().isPresent() ? 1 : 0);
                writeTarget(out, source);
            }
            writeTarget(out, plan.destination());
            out.writeInt(plan.units());
            out.writeInt(plan.effectAttempts());
            out.writeInt(plan.expandedInstructions());
            out.writeLong(plan.estimatedActiveTicks());
            out.writeDouble(plan.estimatedTravel());
            out.writeInt(route.actorRoom());
            out.writeInt(route.destinationRoom());
            out.writeInt(route.checkedInstructions());
        }
        return bytes.toByteArray();
    }

    static BatchRoute.SingleReturn decodeSingleReturn(byte[] bytes, LearnedExecution execution) throws IOException {
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (!readSingleReturnRun(in).equals(execution.request().run()) || !uuid(in).equals(execution.lease())
                || !in.readUTF().equals(execution.responseDigest())) {
                throw new IOException("foreign single-return declaration");
            }
            long tick = in.readLong();
            var read = readRead(in, execution, tick);
            var origin = new Position(tick, in.readDouble(), in.readDouble(), in.readDouble());
            int visits = in.readInt();
            if (visits < 1 || visits > execution.request().quantity()) throw new IOException("single-return visit count");
            var sources = new ArrayList<Learned.Target>(visits);
            for (int visit = 0; visit < visits; visit++) {
                int shape = in.readUnsignedByte();
                if (shape > 2) throw new IOException("single-return visit shape");
                sources.add(readTarget(in, shape != 0, shape == 2));
            }
            var destination = readTarget(in, false);
            var plan = new BatchRoute.Plan(sources, destination, in.readInt(), in.readInt(), in.readInt(),
                in.readLong(), in.readDouble());
            var route = new BatchRoute.SingleReturn(read, origin, plan, in.readInt(), in.readInt(), in.readInt());
            if (!singleReturnScope(execution, route)) throw new IOException("unrelated single-return declaration");
            if (in.read() != -1) throw new IOException("trailing single-return declaration");
            return route;
        } catch (IllegalArgumentException invalid) {
            throw new IOException("invalid single-return declaration", invalid);
        }
    }

    private static boolean singleReturnScope(LearnedExecution execution, BatchRoute.SingleReturn route) {
        long observed = route.origin().tick();
        return execution instanceof Learning.Trial && observed >= execution.observed() && observed < execution.workEnd()
            && route.request().equals(requestRead(execution, observed, "teach", execution.lease()));
    }

    private static void writeAction(DataOutputStream out, LearnedTrial.Action action) throws IOException {
        out.writeInt(action.ordinal());
        out.writeUTF(action.operation().name());
        uuid(out, action.identity());
        out.writeLong(action.observed());
        out.writeBoolean(action.motion().isPresent());
        if (action.motion().isEmpty()) return;
        var move = action.motion().orElseThrow();
        writeRead(out, move.read());
        writeTarget(out, move.target());
        out.writeInt(move.precedingAttempts());
        out.writeDouble(move.previousTravel());
    }

    private static LearnedTrial.Action readAction(DataInputStream in, LearnedExecution execution, int part)
            throws IOException {
        int ordinal = in.readInt();
        var operation = Operation.valueOf(in.readUTF());
        var identity = uuid(in);
        long observed = in.readLong();
        Optional<Learned.Intent> move = Optional.empty();
        boolean effectReach = part != 1;
        if (in.readBoolean()) {
            var read = readRead(in, execution, observed);
            boolean checkedStance = part == CHECKED_STANCE_ARM;
            var target = readTarget(in, part == 8 || checkedStance, checkedStance);
            if (effectReach && target.purpose() != (part == 4 ? Learned.Purpose.DESTINATION : Learned.Purpose.SOURCE)) {
                throw new IOException("mismatched learned reach target");
            }
            move = Optional.of(new Learned.Intent(execution.executionWindow(), read, target, identity, ordinal,
                in.readInt(), in.readDouble(), effectReach, part == 6 || part == 8 || checkedStance));
        } else if (effectReach) throw new IOException("missing effect reach intent");
        return new LearnedTrial.Action(ordinal, operation, identity, observed, move);
    }

    private static void writeTarget(DataOutputStream out, Learned.Target target) throws IOException {
        out.writeUTF(target.purpose().name());
        point(out, target.approach());
        out.writeLong(target.revision());
        if (target.crop().isPresent()) state(out, target.crop().orElseThrow());
        if (target.adjacentCrop().isPresent()) {
            var adjacent = target.adjacentCrop().orElseThrow();
            point(out, adjacent.point());
            state(out, adjacent.state());
            if (adjacent.pickupStance().isPresent()) out.writeUTF(adjacent.pickupStance().orElseThrow().name());
        }
    }

    private static Learned.Target readTarget(DataInputStream in, boolean paired) throws IOException {
        return readTarget(in, paired, false);
    }

    private static Learned.Target readTarget(DataInputStream in, boolean paired, boolean checkedStance) throws IOException {
        var purpose = Learned.Purpose.valueOf(in.readUTF());
        var approach = point(in);
        long revision = in.readLong();
        var crop = purpose == Learned.Purpose.SOURCE ? Optional.of(state(in)) : Optional.<Cells.State>empty();
        Optional<Learned.AdjacentCrop> adjacent = Optional.empty();
        if (paired) {
            var second = point(in);
            var cropAtSecond = state(in);
            var stance = checkedStance ? Optional.of(Learned.PickupStance.valueOf(in.readUTF()))
                : Optional.<Learned.PickupStance>empty();
            adjacent = Optional.of(new Learned.AdjacentCrop(second, cropAtSecond, stance));
        }
        return new Learned.Target(purpose, approach, revision, crop, adjacent);
    }

    private static void writePair(DataOutputStream out, BatchRoute.PairedTrip pair) throws IOException {
        var origin = pair.origin();
        out.writeLong(origin.tick());
        writeRead(out, pair.request());
        out.writeDouble(origin.x());
        out.writeDouble(origin.y());
        out.writeDouble(origin.z());
        writeTarget(out, pair.source());
        writeTarget(out, pair.destination());
        out.writeInt(pair.actorRoom());
        out.writeInt(pair.destinationRoom());
        out.writeInt(pair.instructions());
    }

    private static BatchRoute.PairedTrip readPair(DataInputStream in, LearnedExecution execution) throws IOException {
        long tick = in.readLong();
        var read = readRead(in, execution, tick);
        var origin = new Position(tick, in.readDouble(), in.readDouble(), in.readDouble());
        return new BatchRoute.PairedTrip(read, origin, readTarget(in, true), readTarget(in, false),
            in.readInt(), in.readInt(), in.readInt());
    }

    private static void writeEvidence(DataOutputStream out, LearnedTrial.Evidence evidence) throws IOException {
        switch (evidence) {
            case LearnedTrial.Crop crop -> {
                out.writeByte(1);
                var source = crop.source();
                point(out, source.point());
                state(out, source.state());
                out.writeLong(source.revision());
            }
            case LearnedTrial.MissingCrop missing -> {
                out.writeByte(13);
                point(out, missing.point());
                out.writeLong(missing.revision());
            }
            case LearnedTrial.Motion motion -> {
                var report = motion.report();
                if (report.nativeWaitSince() >= 0) {
                    out.writeByte(12);
                    out.writeLong(report.nativeWaitSince());
                    out.writeBoolean(report.alreadyPresent());
                    out.writeBoolean(report.reachedWhileBraking());
                } else {
                    out.writeByte(report.reachedWhileBraking() ? 11 : report.alreadyPresent() ? 8 : 2);
                }
                out.writeUTF(report.outcome().name());
                out.writeInt(report.workSamples());
                out.writeBoolean(report.stopped());
                out.writeInt(report.samples().size());
                for (var sample : report.samples()) {
                    out.writeLong(sample.tick());
                    out.writeDouble(sample.x());
                    out.writeDouble(sample.y());
                    out.writeDouble(sample.z());
                }
            }
            case LearnedTrial.Harvest harvest -> {
                out.writeByte(3);
                HarvestCodec.write(out, harvest.report());
            }
            case LearnedTrial.Pickup pickup -> {
                out.writeByte(4);
                PickupCodec.write(out, pickup.report());
            }
            case LearnedTrial.Inventory inventory -> {
                out.writeByte(inventory.scoped() ? 9 : 5);
                out.writeLong(inventory.revision());
                PickupCodec.stock(out, inventory.actor());
            }
            case LearnedTrial.Transfer transfer -> {
                out.writeByte(6);
                DepositCodec.write(out, transfer.report());
            }
            case LearnedTrial.LearnedTransfer transfer -> {
                out.writeByte(10);
                DepositCodec.write(out, transfer.report());
            }
            case LearnedTrial.BatchTransfer transfer -> {
                out.writeByte(14);
                writeBatchDebit(out, transfer.report());
            }
            case LearnedTrial.Stopped stopped -> {
                out.writeByte(7);
                out.writeUTF(stopped.reason().name());
                out.writeBoolean(stopped.uncertain());
            }
        }
    }

    private static LearnedTrial.Evidence readEvidence(DataInputStream in, LearnedTrial state, LearnedTrial.Action pending)
            throws IOException {
        var attempt = state.execution().request();
        int kind = in.readUnsignedByte();
        return switch (kind) {
            case 1 -> new LearnedTrial.Crop(new LearnedTrial.Source(point(in), state(in), in.readLong()));
            case 13 -> new LearnedTrial.MissingCrop(point(in), in.readLong());
            case 14 -> new LearnedTrial.BatchTransfer(readBatchDebit(in,
                state.batchDebit().orElseThrow(() -> new IOException("missing committed batch debit"))));
            case 2, 8, 11, 12 -> {
                long nativeWaitSince = kind == 12 ? in.readLong() : -1;
                if (kind == 12 && nativeWaitSince < 0) throw new IOException("missing native owner wait");
                boolean alreadyPresent = kind == 12 ? in.readBoolean() : kind == 8;
                boolean reachedWhileBraking = kind == 12 ? in.readBoolean() : kind == 11;
                var outcome = Outcome.valueOf(in.readUTF());
                int work = in.readInt();
                boolean stopped = in.readBoolean();
                int count = in.readInt();
                if (count < 0 || count > 61) throw new IOException("learned movement samples");
                var path = new ArrayList<Position>(count);
                for (int n = 0; n < count; n++) {
                    path.add(new Position(in.readLong(), in.readDouble(), in.readDouble(), in.readDouble()));
                }
                var intent = pending.motion().orElseThrow(() -> new IOException("missing learned movement arm"));
                yield new LearnedTrial.Motion(new Learned.Report(intent, outcome, path, work, stopped,
                    alreadyPresent, reachedWhileBraking, nativeWaitSince));
            }
            case 3 -> new LearnedTrial.Harvest(required(HarvestCodec.read(in, attempt.scope(), attempt.run(), attempt.trace())));
            case 4 -> new LearnedTrial.Pickup(required(PickupCodec.read(in, state.harvest().orElseThrow())));
            case 5, 9 -> {
                long revision = in.readLong();
                yield new LearnedTrial.Inventory(PickupCodec.stock(in), revision, kind == 9);
            }
            case 6 -> new LearnedTrial.Transfer(required(DepositCodec.read(in, state.held().orElseThrow())));
            case 7 -> new LearnedTrial.Stopped(Reason.valueOf(in.readUTF()), in.readBoolean());
            case 10 -> new LearnedTrial.LearnedTransfer(DepositCodec.read(in,
                state.stockWitness().orElseThrow(() -> new IOException("missing committed custody witness"))));
            default -> throw new IOException("unknown learned evidence");
        };
    }

    private static void writeBatchDebit(DataOutputStream out, BatchDeposit.Report report) throws IOException {
        var ticket = report.ticket();
        out.writeLong(ticket.sequence());
        out.writeLong(ticket.transfer().pickupSequence());
        out.writeUTF(report.outcome().name());
        out.writeBoolean(report.change().isPresent());
        if (report.change().isEmpty()) return;
        var change = report.change().orElseThrow();
        out.writeLong(change.tick());
        out.writeLong(change.revision());
        PickupCodec.stock(out, change.actorBefore());
        PickupCodec.stock(out, change.actorAfter());
        writeSlots(out, change.chestBefore());
        writeSlots(out, change.chestAfter());
    }

    private static BatchDeposit.Report readBatchDebit(DataInputStream in, BatchDeposit.Ticket ticket) throws IOException {
        if (in.readLong() != ticket.sequence() || in.readLong() != ticket.transfer().pickupSequence()) {
            throw new IOException("unrelated batch debit sequence");
        }
        var outcome = TransferOutcome.valueOf(in.readUTF());
        var change = in.readBoolean() ? Optional.of(new TransferChange(ticket.transfer(),
            in.readLong(), in.readLong(), PickupCodec.stock(in), PickupCodec.stock(in), readSlots(in), readSlots(in)))
            : Optional.<TransferChange>empty();
        return new BatchDeposit.Report(ticket, outcome, change);
    }

    private static void writeSlots(DataOutputStream out, Slots slots) throws IOException {
        out.writeInt(slots.ordered().size());
        for (var slot : slots.ordered()) {
            out.writeUTF(slot.stack().item());
            out.writeInt(slot.stack().count());
            out.writeBoolean(slot.acceptsItem());
            out.writeInt(slot.stackLimit());
        }
    }

    private static Slots readSlots(DataInputStream in) throws IOException {
        int count = in.readInt();
        if (count < 1 || count > cc.execution.inventoryread.Contract.DESTINATION_SLOTS) {
            throw new IOException("batch destination slot count");
        }
        var slots = new ArrayList<SlotInfo>(count);
        for (int i = 0; i < count; i++) {
            slots.add(new SlotInfo(new Slot(in.readUTF(), in.readInt()), in.readBoolean(), in.readInt()));
        }
        return new Slots(slots);
    }

    private static boolean sharedFact(Fact fact) {
        return fact == Fact.SOURCE_APPROACH_REQUIRED || fact == Fact.PICKUP_APPROACH_REQUIRED
            || fact == Fact.CREDITED_STOCK_ON_TRIP;
    }

    private static <T> T required(T value) throws IOException {
        if (value == null) throw new IOException("missing learned evidence");
        return value;
    }

    private static void writeCondition(DataOutputStream out, LearnedTrial.Condition condition) throws IOException {
        out.writeInt(condition.ordinal());
        out.writeUTF(condition.fact().name());
        out.writeLong(condition.observed());
        if (condition.contactedDrop().isPresent()) uuid(out, condition.contactedDrop().orElseThrow());
        if (condition.space().isEmpty()) return;
        var space = condition.space().orElseThrow();
        writeRead(out, space.request());
        out.writeLong(space.revision());
        out.writeInt(space.mature());
        out.writeInt(space.space());
        out.writeInt(space.carrying());
        out.writeInt(space.nearestSquared());
        out.writeInt(space.destinationSquared());
    }

    private static LearnedTrial.Condition readCondition(DataInputStream in, LearnedExecution execution, boolean shared)
            throws IOException {
        int ordinal = in.readInt();
        var fact = Fact.valueOf(in.readUTF());
        if (shared != sharedFact(fact)) throw new IOException("mismatched condition format");
        long observed = in.readLong();
        var contactedDrop = fact == Fact.PICKUP_APPROACH_REQUIRED ? Optional.of(uuid(in)) : Optional.<UUID>empty();
        var space = fact == Fact.SPACE ? Optional.of(new Tasks.Facts(readRead(in, execution, observed), in.readLong(),
            observed, in.readInt(), in.readInt(), in.readInt(), in.readInt(), in.readInt())) : Optional.<Tasks.Facts>empty();
        return new LearnedTrial.Condition(ordinal, fact, observed, space, contactedDrop);
    }

    private static void writeRead(DataOutputStream out, Tasks.Read read) throws IOException {
        out.writeUTF(read.intent().operation());
        uuid(out, read.context().predecessor());
    }

    private static Tasks.Read readRead(DataInputStream in, LearnedExecution execution, long tick) throws IOException {
        return requestRead(execution, tick, in.readUTF(), uuid(in));
    }

    private static Tasks.Read requestRead(LearnedExecution execution, long tick, String operation, UUID predecessor) {
        var attempt = execution.request();
        var active = execution.executionWindow();
        var grant = attempt.grant();
        var scope = attempt.scope();
        var context = new Context(scope, attempt.epoch(), attempt.run(), attempt.generation(), active.cutoff(),
            new Budget(active.entry(), active.cutoff(), Learning.SETTLEMENT_RESERVE), 1, predecessor, tick, false);
        var subject = new PrincipalSource(scope.world(), scope.principal(), attempt.epoch(), Host.SERVER);
        var request = new Intent(Form.COMMAND, operation, grant.key(),
            Map.of("source", grant.source(), "destination", grant.destination(), "quantity", Integer.toString(attempt.quantity())),
            false);
        return new Tasks.Read(context, subject, request, grant);
    }

    private static void point(DataOutputStream out, Tasks.Point point) throws IOException {
        out.writeInt(point.x());
        out.writeInt(point.y());
        out.writeInt(point.z());
    }

    private static Tasks.Point point(DataInputStream in) throws IOException {
        return new Tasks.Point(in.readInt(), in.readInt(), in.readInt());
    }

    private static void state(DataOutputStream out, Cells.State state) throws IOException {
        out.writeUTF(state.block());
        out.writeInt(state.properties().size());
        for (var property : new TreeMap<>(state.properties()).entrySet()) {
            out.writeUTF(property.getKey());
            out.writeUTF(property.getValue());
        }
    }

    private static Cells.State state(DataInputStream in) throws IOException {
        var block = in.readUTF();
        int count = in.readInt();
        if (count < 0 || count > 32) throw new IOException("learned cell properties");
        var values = new TreeMap<String,String>();
        for (int n = 0; n < count; n++) {
            if (values.put(in.readUTF(), in.readUTF()) != null) throw new IOException("duplicate learned cell property");
        }
        return new Cells.State(block, values);
    }

    private static void uuid(DataOutputStream out, UUID id) throws IOException {
        out.writeLong(id.getMostSignificantBits());
        out.writeLong(id.getLeastSignificantBits());
    }

    private static UUID uuid(DataInputStream in) throws IOException {
        return new UUID(in.readLong(), in.readLong());
    }
}
