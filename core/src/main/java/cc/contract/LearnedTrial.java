package cc.contract;

import cc.contract.Tasks.Point;
import cc.contract.Tasks.Read;
import cc.contract.Types.Context;
import cc.contract.Outcomes.Reason;
import cc.execution.deposit.Contract.TransferReport;
import cc.execution.deposit.Contract.TransferTicket;
import cc.execution.deposit.Contract.TransferOutcome;
import cc.execution.deposit.LearnedDeposit;
import cc.execution.inventoryread.Contract.Stock;
import cc.execution.movement.Learned;
import cc.research.generationrequest.Contract.Candidate;
import cc.research.generationrequest.Contract.Fact;
import cc.research.generationrequest.Contract.Operation;
import cc.research.generationrequest.OrderedCursor;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Shared validation of a live or historically recorded prefix of one exact checked program. */
public final class LearnedTrial {
    private static final int MAX_ACTIONS = 32;

    public record Source(Point point, Cells.State state, long revision) {
        public Source {
            Objects.requireNonNull(point);
            Objects.requireNonNull(state);
            if (revision < 0) throw new IllegalArgumentException("source revision");
        }
    }

    public record Action(int ordinal, Operation operation, UUID identity, long observed,
                         Optional<Learned.Intent> motion) {
        public Action {
            Objects.requireNonNull(operation);
            Objects.requireNonNull(identity);
            Objects.requireNonNull(motion);
            if (ordinal < 1 || ordinal > 256 || observed < 0) throw new IllegalArgumentException("ordered action");
            boolean moves = operation == Operation.WALK_SOURCE || operation == Operation.WALK_DESTINATION;
            if (moves != motion.isPresent()) throw new IllegalArgumentException("unbound ordered movement");
            if (moves) {
                var intent = motion.orElseThrow();
                var role = operation == Operation.WALK_SOURCE ? Learned.Purpose.SOURCE : Learned.Purpose.DESTINATION;
                if (intent.ordinal() != ordinal || !intent.operation().equals(identity) || intent.target().purpose() != role
                    || intent.read().context().tick() != observed) {
                    throw new IllegalArgumentException("ordered movement identity");
                }
            }
        }

        public long position() { return 10L + 2L * ordinal; }
    }

    public sealed interface Evidence permits Crop, Motion, Harvest, Pickup, Inventory, Transfer, LearnedTransfer, Stopped {}
    public record Crop(Source source) implements Evidence {}
    public record Motion(Learned.Report report) implements Evidence {}
    public record Harvest(cc.execution.harvest.Contract.Report report) implements Evidence {}
    public record Pickup(cc.execution.pickup.Contract.Report report) implements Evidence {}
    public record Inventory(Stock actor, long revision, boolean scoped) implements Evidence {
        public Inventory(Stock actor, long revision) { this(actor, revision, false); }

        public Inventory {
            Objects.requireNonNull(actor);
            if (revision < 0) throw new IllegalArgumentException("inventory revision");
        }
    }
    public record Transfer(TransferReport report) implements Evidence {}
    public record LearnedTransfer(LearnedDeposit.Report report) implements Evidence {}
    public record Stopped(Reason reason, boolean uncertain) implements Evidence {
        public Stopped {
            if (reason == null || reason == Reason.NONE) throw new IllegalArgumentException("missing stop reason");
        }
    }

    public record Result(Action action, long observed, Evidence evidence) {
        public Result {
            Objects.requireNonNull(evidence);
            if (observed < action.observed()) throw new IllegalArgumentException("result before intent");
        }

        public long position() { return action.position() + 1; }
    }

    public record Condition(int ordinal, Fact fact, long observed, Optional<Tasks.Facts> space) {
        public Condition {
            Objects.requireNonNull(fact);
            Objects.requireNonNull(space);
            if (ordinal < 1 || ordinal > 256 || observed < 0 || space.isPresent() != (fact == Fact.SPACE)) {
                throw new IllegalArgumentException("ordered condition");
            }
        }

        public long position() { return 10L + 2L * ordinal; }
    }

    private final LearnedExecution execution;
    private final OrderedCursor cursor;
    private final Set<UUID> identities = new HashSet<>();
    private final Set<Point> harvestedCells = new HashSet<>();
    private final List<TransferReport> transfers = new ArrayList<>();
    private final List<TransferTicket> creditedTransfers = new ArrayList<>();
    private Action pending;
    private Source selected;
    private Point reachedSource;
    private cc.execution.harvest.Contract.Report harvested;
    private cc.execution.pickup.Contract.Report collected;
    private LearnedDeposit.Witness stockWitness;
    private long pickupPosition;
    private boolean observedRipe, reachedDestination, inventoried;
    private int attempts;
    private long latest, activeObservation;
    private double travel;
    private Stopped stopped;

    public LearnedTrial(Learning.Trial trial, Candidate verified) {
        this((LearnedExecution) trial, verified);
    }

    public LearnedTrial(LearnedExecution execution, Candidate verified) {
        if (verified.fixtures() != 4 || !Learning.digest(verified.response().getBytes(java.nio.charset.StandardCharsets.UTF_8))
            .equals(execution.responseDigest())) {
            throw new IllegalArgumentException("unrelated checked program");
        }
        this.execution = execution;
        var request = execution.request();
        cursor = new OrderedCursor(verified.program(), request.quantity());
        latest = activeObservation = execution.observed();
        identities.addAll(List.of(request.run(), request.trace(), execution.lease(), execution.proof()));
    }

    public Learning.Trial trial() { return (Learning.Trial) execution; }
    public LearnedExecution execution() { return execution; }
    public OrderedCursor.Node next() { return cursor.next(); }
    public Optional<Source> selected() { return Optional.ofNullable(selected); }
    public Optional<Point> reachedSource() { return Optional.ofNullable(reachedSource); }
    public Set<Point> harvestedCells() { return Set.copyOf(harvestedCells); }
    public Optional<Action> pending() { return Optional.ofNullable(pending); }
    public Optional<Stopped> stopped() { return Optional.ofNullable(stopped); }
    public List<TransferReport> transfers() { return List.copyOf(transfers); }
    public Optional<cc.execution.harvest.Contract.Report> harvest() { return Optional.ofNullable(harvested); }
    public Optional<cc.execution.pickup.Contract.Report> held() { return Optional.ofNullable(collected); }
    public Optional<LearnedDeposit.Witness> stockWitness() { return Optional.ofNullable(stockWitness); }
    public int attempts() { return attempts; }
    public double travel() { return travel; }
    public long latest() { return latest; }
    public boolean delivered() { return creditedTransfers.size() == execution.request().quantity(); }

    public DeliveryProgress.Recovered projection(long settled, Reason reason) {
        if (settled < latest || settled > execution.executionWindow().cutoff() || delivered() != (reason == Reason.NONE)
            || pending != null && reason != Reason.STORAGE_UNAVAILABLE && reason != Reason.INTERRUPTED
                && settled < execution.workEnd()) {
            throw new IllegalArgumentException("unbound learned settlement");
        }
        var receipts = new ArrayList<UUID>();
        for (var transfer : creditedTransfers) {
            var pickup = transfer.pickup().ticket();
            pickup.origin().change().orElseThrow().drops().forEach(drop -> receipts.add(drop.entity()));
            receipts.add(pickup.operation());
            receipts.add(transfer.operation());
        }
        var clock = new DeliveryProgress.LiveBoundary(activeObservation, settled);
        return new DeliveryProgress.Recovered(execution.request().grant().actor(), execution.executionWindow().cutoff(),
            execution.request().quantity(), creditedTransfers.size(), receipts, Optional.of(clock));
    }

    private boolean ready(long observed) {
        return !delivered() && pending == null && stopped == null && observed >= latest && observed < execution.workEnd();
    }

    public boolean permits(Action action) {
        if (!ready(action.observed()) || !(next() instanceof OrderedCursor.Command node)
            || node.ordinal() != action.ordinal() || node.operation() != action.operation()
            || identities.contains(action.identity()) || effect(action.operation()) && attempts >= MAX_ACTIONS) {
            return false;
        }
        return switch (action.operation()) {
            case OBSERVE -> harvested == null && collected == null;
            case WALK_SOURCE -> permitsMotion(action) && harvested == null && collected == null
                && (selected == null || selected.point().equals(action.motion().orElseThrow().target().approach()));
            case WALK_DESTINATION -> permitsMotion(action) && collected != null;
            case HARVEST -> observedRipe && selected != null && selected.point().equals(reachedSource)
                && harvested == null && collected == null && !harvestedCells.contains(selected.point());
            case PICKUP -> harvested != null && collected == null;
            case INVENTORY -> collected != null;
            case TRANSFER -> reachedDestination && collected != null && inventoried;
        };
    }

    private boolean permitsMotion(Action action) {
        var intent = action.motion().orElseThrow();
        return intent.executionWindow().equals(execution.executionWindow()) && intent.precedingAttempts() == attempts
            && Double.compare(intent.previousTravel(), travel) == 0
            && (execution instanceof Learning.Trial || boundWork(intent.read()));
    }

    private static boolean effect(Operation operation) {
        return operation != Operation.OBSERVE && operation != Operation.INVENTORY;
    }

    public void arm(Action action) {
        if (!permits(action)) throw new IllegalArgumentException("ordered action refused");
        identities.add(action.identity());
        if (effect(action.operation())) attempts++;
        latest = activeObservation = action.observed();
        pending = action;
    }

    public boolean permits(Result result) {
        if (pending == null || !pending.equals(result.action()) || result.observed() < latest
            || result.observed() > execution.executionWindow().cutoff()) {
            return false;
        }
        var evidence = result.evidence();
        if (evidence instanceof Stopped) return true;
        return switch (pending.operation()) {
            case OBSERVE -> evidence instanceof Crop crop && valid(crop.source());
            case WALK_SOURCE, WALK_DESTINATION -> evidence instanceof Motion motion
                && motion.report().intent().equals(pending.motion().orElseThrow())
                && (motion.report().samples().isEmpty() || motion.report().samples().getLast().tick() <= result.observed());
            case HARVEST -> evidence instanceof Harvest harvest && valid(harvest, result.observed());
            case PICKUP -> evidence instanceof Pickup pickup && valid(pickup, result.observed());
            case INVENTORY -> evidence instanceof Inventory read && valid(read, result.observed());
            case TRANSFER -> stockWitness == null
                ? evidence instanceof Transfer transfer && valid(transfer, result.observed())
                : evidence instanceof LearnedTransfer learned && valid(learned, result.observed());
        };
    }

    private boolean valid(Source source) {
        var grant = execution.request().grant();
        return source != null && Cells.inside(grant, source.point()) && source.state().block().equals(grant.crop())
            && !harvestedCells.contains(source.point()) && (reachedSource == null || reachedSource.equals(source.point()))
            && (selected == null || selected.point().equals(source.point()));
    }

    private boolean valid(Harvest measurement, long observed) {
        var report = measurement.report();
        var ticket = report.ticket();
        var attempt = execution.request();
        var cell = ticket.grant();
        boolean matches = ticket.collecting() && ticket.scope().equals(attempt.scope()) && ticket.run().equals(attempt.run())
            && ticket.trace().equals(attempt.trace()) && ticket.epoch() == attempt.epoch() && ticket.generation() == attempt.generation()
            && ticket.deadline() == execution.executionWindow().cutoff() && cell.first().equals(selected.point())
            && sameFields(cell, attempt.grant());
        if (!matches) return false;
        return report.change().map(change -> change.tick() >= pending.observed() && change.tick() <= observed
            && change.before().equals(selected.state()) && change.revision() >= selected.revision()
            && change.drops().stream().noneMatch(drop -> identities.contains(drop.entity()))).orElse(true);
    }

    private static boolean sameFields(Tasks.Grant cell, Tasks.Grant source) {
        return cell.equals(new Tasks.Grant(source.world(), source.principal(), source.actor(), source.dimension(),
            source.key(), source.crop(), source.item(), source.source(), cell.first(), 1, 1, source.destination(), source.target()));
    }

    private boolean valid(Pickup measurement, long observed) {
        var report = measurement.report();
        return report.ticket().origin().equals(harvested) && report.ticket().operation().equals(pending.identity())
            && report.change().map(change -> change.tick() >= pending.observed() && change.tick() <= observed).orElse(true);
    }

    private boolean valid(Inventory read, long observed) {
        if (read.revision() < collected.ticket().origin().change().orElseThrow().revision()) return false;
        return read.scoped()
            ? collected.ticket().live(observed) && LearnedDeposit.preservesCredit(collected, read.actor())
            : collected.change().orElseThrow().after().equals(read.actor());
    }

    private boolean valid(LearnedTransfer measurement, long observed) {
        var report = measurement.report();
        var ticket = report.ticket();
        return ticket.witness().equals(stockWitness) && ticket.transfer().pickup().equals(collected)
            && ticket.transfer().operation().equals(pending.identity()) && ticket.transfer().pickupSequence() == pickupPosition
            && report.change().map(change -> change.tick() >= pending.observed() && change.tick() <= observed).orElse(true);
    }

    private boolean valid(Transfer measurement, long observed) {
        var report = measurement.report();
        return report.ticket().pickup().equals(collected) && report.ticket().operation().equals(pending.identity())
            && report.change().map(change -> change.tick() >= pending.observed() && change.tick() <= observed).orElse(true);
    }

    public boolean permits(Condition condition) {
        if (!ready(condition.observed()) || !(next() instanceof OrderedCursor.Condition next)
            || next.ordinal() != condition.ordinal() || next.guard().condition() != condition.fact()) return false;
        return condition.space().map(proof -> matches(proof.request(), condition.observed())).orElse(true);
    }

    private boolean matches(Read read, long observed) {
        var attempt = execution.request();
        Context now = read.context();
        return read.grant().equals(attempt.grant()) && read.quantity() == attempt.quantity()
            && now.scope().equals(attempt.scope()) && now.run().equals(attempt.run()) && now.epoch() == attempt.epoch()
            && now.generation() == attempt.generation() && now.tick() == observed
            && now.deadline() == execution.executionWindow().cutoff() && now.budget().start() == execution.executionWindow().entry()
            && now.budget().reserve() == Learning.SETTLEMENT_RESERVE
            && (execution instanceof Learning.Trial || boundWork(read));
    }

    private boolean boundWork(Read read) {
        return "work".equals(read.intent().operation()) && execution.lease().equals(read.context().predecessor());
    }

    public void observe(Condition condition) {
        if (!permits(condition)) throw new IllegalArgumentException("ordered condition refused");
        boolean holds = switch (condition.fact()) {
            case MATURE -> observedRipe;
            case HOLDING -> inventoried && collected != null;
            case SPACE -> condition.space().orElseThrow().space() > 0;
        };
        latest = activeObservation = condition.observed();
        cursor.observe((OrderedCursor.Condition) next(), holds);
    }

    public void accept(Result result) {
        if (!permits(result)) throw new IllegalArgumentException("ordered result refused");
        latest = result.observed();
        if (latest < execution.workEnd()) activeObservation = latest;
        pending = null;
        switch (result.evidence()) {
            case Crop crop -> {
                selected = crop.source();
                observedRipe = true;
            }
            case Motion motion -> moved(motion.report());
            case Harvest harvest -> harvested(harvest.report());
            case Pickup pickup -> {
                collected(pickup.report());
                pickupPosition = result.action().position();
            }
            case Inventory observation -> {
                inventoried = true;
                stockWitness = observation.scoped()
                    ? new LearnedDeposit.Witness(collected, observation.actor(), observation.revision(), latest) : null;
            }
            case Transfer transfer -> {
                var report = transfer.report();
                if (report.delivered() == 1) transfers.add(report);
                transferred(report.ticket(), report.outcome());
            }
            case LearnedTransfer transfer -> transferred(transfer.report().ticket().transfer(), transfer.report().outcome());
            case Stopped stop -> stopped = stop;
        }
        if (stopped == null) cursor.complete((OrderedCursor.Command) next());
    }

    private void moved(Learned.Report report) {
        travel += report.travel();
        if (report.outcome() != cc.execution.movement.Contract.Outcome.ARRIVED) {
            fail(report.outcome() == cc.execution.movement.Contract.Outcome.UNCERTAIN);
            return;
        }
        var target = report.intent().target();
        reachedDestination = target.purpose() == Learned.Purpose.DESTINATION;
        reachedSource = reachedDestination ? null : target.approach();
    }

    private void harvested(cc.execution.harvest.Contract.Report report) {
        report.change().ifPresent(change -> {
            harvestedCells.add(report.ticket().grant().first());
            change.drops().forEach(drop -> identities.add(drop.entity()));
        });
        if (report.outcome() != cc.execution.harvest.Contract.Outcome.HARVESTED) {
            fail(report.outcome() == cc.execution.harvest.Contract.Outcome.UNCERTAIN);
            return;
        }
        harvested = report;
        observedRipe = false;
    }

    private void collected(cc.execution.pickup.Contract.Report report) {
        if (report.held() != 1) {
            fail(report.outcome() == cc.execution.pickup.Contract.Outcome.UNCERTAIN);
            return;
        }
        collected = report;
        inventoried = false;
        stockWitness = null;
    }

    private void transferred(TransferTicket ticket, TransferOutcome outcome) {
        if (outcome != TransferOutcome.TRANSFERRED) {
            fail(outcome == TransferOutcome.UNCERTAIN);
            return;
        }
        creditedTransfers.add(ticket);
        selected = null;
        harvested = null;
        collected = null;
        inventoried = false;
        stockWitness = null;
    }

    private void fail(boolean uncertain) {
        stopped = new Stopped(Reason.ACTION_FAILED, uncertain);
    }
}
