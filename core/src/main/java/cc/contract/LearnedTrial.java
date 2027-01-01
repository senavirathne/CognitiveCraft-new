package cc.contract;

import cc.contract.Tasks.Point;
import cc.contract.Tasks.Read;
import cc.contract.Types.Context;
import cc.contract.Outcomes.Reason;
import cc.execution.deposit.Contract.TransferReport;
import cc.execution.deposit.Contract.TransferTicket;
import cc.execution.deposit.Contract.TransferOutcome;
import cc.execution.deposit.LearnedDeposit;
import cc.execution.deposit.BatchDeposit;
import cc.execution.inventoryread.Contract.Stock;
import cc.execution.movement.Learned;
import cc.execution.movement.BatchRoute;
import cc.research.generationrequest.Contract.Candidate;
import cc.research.generationrequest.Contract.Fact;
import cc.research.generationrequest.Contract.Format;
import cc.research.generationrequest.Contract.Instruction;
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

    public sealed interface Evidence permits Crop, MissingCrop, Motion, Harvest, Pickup, Inventory, Transfer,
        LearnedTransfer, BatchTransfer, Stopped {}
    public record Crop(Source source) implements Evidence {}
    public record MissingCrop(Point point, long revision) implements Evidence {
        public MissingCrop {
            Objects.requireNonNull(point);
            if (revision < 0) throw new IllegalArgumentException("missing crop revision");
        }
    }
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
    public record BatchTransfer(BatchDeposit.Report report) implements Evidence {}
    public record Stopped(Reason reason, boolean uncertain) implements Evidence {
        public Stopped {
            if (reason == null || reason == Reason.NONE) throw new IllegalArgumentException("missing stop reason");
        }
    }

    public record Result(Action action, long observed, Evidence evidence, boolean foldsReadGuard) {
        public Result(Action action, long observed, Evidence evidence) {
            this(action, observed, evidence, false);
        }

        public Result {
            Objects.requireNonNull(evidence);
            if (observed < action.observed()) throw new IllegalArgumentException("result before intent");
        }

        public long position() { return action.position() + 1; }
    }

    public record Condition(int ordinal, Fact fact, long observed, Optional<Tasks.Facts> space,
                            Optional<UUID> contactedDrop) {
        public Condition(int ordinal, Fact fact, long observed, Optional<Tasks.Facts> space) {
            this(ordinal, fact, observed, space, Optional.empty());
        }

        public Condition {
            Objects.requireNonNull(fact);
            Objects.requireNonNull(space);
            Objects.requireNonNull(contactedDrop);
            if (ordinal < 1 || ordinal > 256 || observed < 0 || space.isPresent() != (fact == Fact.SPACE)
                || contactedDrop.isPresent() != (fact == Fact.PICKUP_APPROACH_REQUIRED)) {
                throw new IllegalArgumentException("ordered condition");
            }
        }

        public long position() { return 10L + 2L * ordinal; }
    }

    private final LearnedExecution execution;
    private final Format format;
    private final List<Instruction> program;
    private final BatchDeposit batch;
    private final int sharedInstructionBound;
    private OrderedCursor cursor;
    private BatchRoute.PairedTrip route;
    private BatchRoute.SingleReturn singleReturnRoute;
    private int examined, visited;
    private UUID readyDrop;
    private Inventory batchInventory;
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
        format = verified.format();
        program = verified.program();
        var request = execution.request();
        if (format != Format.SEQUENTIAL && (!(execution instanceof Learning.Trial)
                || sharedTrip() && request.quantity() != 2)) {
            throw new IllegalArgumentException("batch format requires scoped trial authority");
        }
        batch = format == Format.SEQUENTIAL ? null : new BatchDeposit(execution);
        sharedInstructionBound = sharedTrip()
            ? cc.research.irvalidation.Real.sharedInstructionBound(program, request.quantity()) : 0;
        cursor = switch (format) {
            case SEQUENTIAL -> new OrderedCursor(program, request.quantity());
            case SHARED_TRIP -> new OrderedCursor(program, request.quantity(), batch::held);
            case SINGLE_RETURN -> null;
        };
        latest = activeObservation = execution.observed();
        identities.addAll(List.of(request.run(), request.trace(), execution.lease(), execution.proof()));
    }

    public Learning.Trial trial() { return (Learning.Trial) execution; }
    public LearnedExecution execution() { return execution; }
    public OrderedCursor.Node next() {
        if (cursor == null) throw new IllegalStateException("ordered visits require a bound route");
        return cursor.next();
    }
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
    public boolean sharedTrip() { return format == Format.SHARED_TRIP; }
    public boolean singleReturn() { return format == Format.SINGLE_RETURN; }
    public int sharedInstructionBound() { return sharedInstructionBound; }
    public Optional<BatchRoute.PairedTrip> route() { return Optional.ofNullable(route); }
    public Optional<BatchRoute.SingleReturn> singleReturnRoute() { return Optional.ofNullable(singleReturnRoute); }
    public Optional<BatchDeposit.Ticket> batchDebit() { return batch == null ? Optional.empty() : batch.pending(); }

    public Optional<Point> nextPairedSource() {
        return route == null ? Optional.empty() : nextBoundSource(route.source());
    }

    public Optional<Learned.Target> nextVisit() {
        if (singleReturnRoute == null || visited == singleReturnRoute.plan().sources().size()) return Optional.empty();
        return Optional.of(singleReturnRoute.plan().sources().get(visited));
    }

    public Optional<Point> nextBatchSource() {
        return singleReturn() ? nextBoundSource(currentVisit()) : nextPairedSource();
    }

    private Learned.Target currentVisit() {
        if (!singleReturn()) return route == null ? null : route.source();
        return visited == 0 ? null : singleReturnRoute.plan().sources().get(visited - 1);
    }

    private Optional<Point> nextBoundSource(Learned.Target visit) {
        if (visit == null || examined >= 2) return Optional.empty();
        return examined == 0 ? Optional.of(visit.approach()) : visit.adjacentCrop().map(Learned.AdjacentCrop::point);
    }

    public boolean permits(BatchRoute.PairedTrip trip) {
        long observed = trip.request().context().tick();
        return sharedTrip() && route == null && ready(observed) && trip.instructions() == sharedInstructionBound
            && matches(trip.request(), observed) && execution.lease().equals(trip.request().context().predecessor());
    }

    public void bind(BatchRoute.PairedTrip trip) {
        if (!permits(trip)) throw new IllegalArgumentException("unrelated paired trip");
        route = trip;
        latest = activeObservation = trip.request().context().tick();
    }

    public boolean permits(BatchRoute.SingleReturn declaration) {
        var read = declaration.request();
        long observed = read.context().tick();
        if (!singleReturn() || singleReturnRoute != null || !ready(observed) || !matches(read, observed)
            || !execution.lease().equals(read.context().predecessor()) || !"teach".equals(read.intent().operation())) {
            return false;
        }
        return declaration.checkedInstructions() == cc.research.irvalidation.Real.singleReturnInstructionBound(
            program, execution.request().quantity(), visitSizes(declaration));
    }

    public void bind(BatchRoute.SingleReturn declaration) {
        if (!permits(declaration)) throw new IllegalArgumentException("unrelated ordered route");
        cursor = new OrderedCursor(program, execution.request().quantity(), visitSizes(declaration), batch::held);
        singleReturnRoute = declaration;
        latest = activeObservation = declaration.request().context().tick();
    }

    private static List<Integer> visitSizes(BatchRoute.SingleReturn declaration) {
        return declaration.plan().sources().stream().map(visit -> visit.adjacentCrop().isPresent() ? 2 : 1).toList();
    }

    private boolean routeBound() {
        return batch == null || route != null || singleReturnRoute != null;
    }

    public DeliveryProgress.Recovered projection(long settled, Reason reason) {
        if (settled < latest || settled > execution.executionWindow().cutoff() || delivered() != (reason == Reason.NONE)
            || pending != null && reason != Reason.STORAGE_UNAVAILABLE && reason != Reason.INTERRUPTED
                && settled < execution.workEnd()) {
            throw new IllegalArgumentException("unbound learned settlement");
        }
        return delivery(Optional.of(new DeliveryProgress.LiveBoundary(activeObservation, settled)));
    }

    /** A restart preserves only attributable transfers, without creating a live time window. */
    public DeliveryProgress.Recovered recovered() {
        return delivery(Optional.empty());
    }

    private DeliveryProgress.Recovered delivery(Optional<DeliveryProgress.LiveBoundary> boundary) {
        var receipts = new ArrayList<UUID>();
        for (var transfer : creditedTransfers) {
            var pickup = transfer.pickup().ticket();
            pickup.origin().change().orElseThrow().drops().forEach(drop -> receipts.add(drop.entity()));
            receipts.add(pickup.operation());
            receipts.add(transfer.operation());
        }
        return new DeliveryProgress.Recovered(execution.request().grant().actor(), execution.executionWindow().cutoff(),
            execution.request().quantity(), creditedTransfers.size(), receipts, boundary, boundary.isEmpty());
    }

    private boolean ready(long observed) {
        return !delivered() && pending == null && stopped == null && observed >= latest && observed < execution.workEnd();
    }

    public boolean permits(Action action) {
        if (!ready(action.observed()) || !routeBound()
            || !(next() instanceof OrderedCursor.Command node)
            || node.ordinal() != action.ordinal() || node.operation() != action.operation()
            || identities.contains(action.identity()) || effect(action.operation()) && attempts >= MAX_ACTIONS) {
            return false;
        }
        if (batch != null) return permitsBatch(action);
        return switch (action.operation()) {
            case OBSERVE -> harvested == null && collected == null;
            case WALK_SOURCE -> permitsMotion(action) && harvested == null && collected == null
                && (selected == null || selected.point().equals(action.motion().orElseThrow().target().approach()));
            case WALK_DESTINATION -> permitsMotion(action) && collected != null;
            case WALK_PICKUP -> false;
            case HARVEST -> observedRipe && selected != null && selected.point().equals(reachedSource)
                && harvested == null && collected == null && !harvestedCells.contains(selected.point());
            case PICKUP -> harvested != null && collected == null;
            case INVENTORY -> collected != null;
            case TRANSFER -> reachedDestination && collected != null && inventoried;
        };
    }

    private boolean permitsBatch(Action action) {
        return switch (action.operation()) {
            case OBSERVE -> harvested == null && selected == null && nextBatchSource().isPresent();
            case WALK_SOURCE -> !reachedDestination && harvested == null && permitsMotion(action) && permitsVisit(action);
            case WALK_DESTINATION -> batch.held() > 0 && !reachedDestination && permitsMotion(action)
                && permitsReturn(action);
            case HARVEST -> observedRipe && selected != null && reachedSource != null && !reachedDestination
                && harvested == null && !harvestedCells.contains(selected.point());
            case PICKUP -> harvested != null && readyDrop != null && reachedSource != null && !reachedDestination;
            case INVENTORY -> reachedDestination && batch.held() > 0;
            case TRANSFER -> reachedDestination && inventoried && batchInventory != null
                && batch.corroborates(batchInventory.actor(), batchInventory.revision(), action.observed());
            case WALK_PICKUP -> false;
        };
    }

    private boolean permitsVisit(Action action) {
        var target = action.motion().orElseThrow().target();
        if (!singleReturn()) return selected != null && reachedSource == null && route.source().equals(target);
        return selected == null && nextBatchSource().isEmpty() && nextVisit().filter(target::equals).isPresent();
    }

    private boolean permitsReturn(Action action) {
        var target = action.motion().orElseThrow().target();
        if (!singleReturn()) return route.destination().equals(target);
        return selected == null && nextBatchSource().isEmpty() && nextVisit().isEmpty()
            && singleReturnRoute.plan().destination().equals(target);
    }

    private boolean permitsMotion(Action action) {
        var intent = action.motion().orElseThrow();
        return (batch != null || intent.target().adjacentCrop().isEmpty())
            && intent.executionWindow().equals(execution.executionWindow()) && intent.precedingAttempts() == attempts
            && Double.compare(intent.previousTravel(), travel) == 0
            && (batch != null ? execution.lease().equals(intent.read().context().predecessor())
                : execution instanceof Learning.Trial || boundWork(intent.read()));
    }

    private static boolean effect(Operation operation) {
        return operation != Operation.OBSERVE && operation != Operation.INVENTORY;
    }

    public void arm(Action action) {
        if (!permits(action)) throw new IllegalArgumentException("ordered action refused");
        if (batch != null && action.operation() == Operation.TRANSFER) {
            batch.arm(batchInventory.actor(), batchInventory.revision(), action.observed(), action.position(),
                action.identity()).orElseThrow(() -> new IllegalArgumentException("unbound shared debit"));
        }
        identities.add(action.identity());
        if (effect(action.operation())) attempts++;
        latest = activeObservation = action.observed();
        pending = action;
    }

    public Result withAdjacentReadGuard(Result result) {
        return canFoldReadGuard(result)
            ? new Result(result.action(), result.observed(), result.evidence(), true) : result;
    }

    private boolean canFoldReadGuard(Result result) {
        if (!singleReturn() || pending == null || !pending.equals(result.action())
            || result.observed() >= execution.workEnd()) return false;
        var evidence = result.evidence();
        if (evidence instanceof Crop || evidence instanceof MissingCrop) return cursor.guardFollows(Fact.MATURE);
        return evidence instanceof Inventory read && read.scoped() && cursor.guardFollows(Fact.HOLDING);
    }

    /** Propose an intent only. The confirmed pair still passes through accept and arm in order. */
    public Optional<Action> adjacentTransfer(Result result, UUID identity) {
        if (!singleReturn() || !result.foldsReadGuard() || !(result.evidence() instanceof Inventory)
            || !permits(result) || batch.held() <= 0 || attempts >= MAX_ACTIONS || identities.contains(identity)
            || !cursor.guardStartsWith(Fact.HOLDING, Operation.TRANSFER)) return Optional.empty();
        return Optional.of(new Action(result.action().ordinal() + 2, Operation.TRANSFER, identity,
            result.observed(), Optional.empty()));
    }

    /** Only propose the first authorized effect. Its receipt remains a separate operation. */
    public Optional<Action> adjacentHarvest(Result result, UUID identity) {
        if (!singleReturn() || !result.foldsReadGuard() || !(result.evidence() instanceof Crop crop)
            || !permits(result) || reachedSource == null || reachedDestination || harvested != null
            || harvestedCells.contains(crop.source().point()) || attempts >= MAX_ACTIONS || identities.contains(identity)
            || !cursor.guardStartsWith(Fact.MATURE, Operation.HARVEST)) return Optional.empty();
        return Optional.of(new Action(result.action().ordinal() + 2, Operation.HARVEST, identity,
            result.observed(), Optional.empty()));
    }

    public Optional<Action> adjacentPickup(Condition contact, UUID identity) {
        if (!singleReturn() || contact.fact() != Fact.PICKUP_APPROACH_REQUIRED || !permits(contact)
            || reachedSource == null || reachedDestination || attempts >= MAX_ACTIONS || identities.contains(identity)
            || contact.ordinal() >= 256) return Optional.empty();
        var body = ((OrderedCursor.Condition) next()).guard().body();
        if (body.isEmpty() || body.getFirst() != Operation.PICKUP) return Optional.empty();
        return Optional.of(new Action(contact.ordinal() + 1, Operation.PICKUP, identity,
            contact.observed(), Optional.empty()));
    }

    public boolean permits(Result result) {
        if (pending == null || !pending.equals(result.action()) || result.observed() < latest
            || result.observed() > execution.executionWindow().cutoff()
            || result.foldsReadGuard() && !canFoldReadGuard(result)) {
            return false;
        }
        var evidence = result.evidence();
        if (evidence instanceof Stopped) return true;
        return switch (pending.operation()) {
            case OBSERVE -> evidence instanceof Crop crop && valid(crop.source())
                || evidence instanceof MissingCrop missing && validMissing(missing);
            case WALK_SOURCE, WALK_DESTINATION -> evidence instanceof Motion motion
                && motion.report().intent().equals(pending.motion().orElseThrow())
                && motion.report().observedBy(result.observed());
            case WALK_PICKUP -> false;
            case HARVEST -> evidence instanceof Harvest harvest && valid(harvest, result.observed());
            case PICKUP -> evidence instanceof Pickup pickup && valid(pickup, result.observed());
            case INVENTORY -> evidence instanceof Inventory read && valid(read, result.observed());
            case TRANSFER -> validTransfer(evidence, result.observed());
        };
    }

    private boolean validMissing(MissingCrop missing) {
        return nextBatchSource().filter(missing.point()::equals).isPresent()
            && missing.revision() >= currentVisit().revision();
    }

    private boolean validTransfer(Evidence evidence, long observed) {
        if (batch != null) {
            return evidence instanceof BatchTransfer transfer
                && batch.pending().filter(transfer.report().ticket()::equals).isPresent()
                && transfer.report().change().map(change -> change.tick() >= pending.observed() && change.tick() <= observed)
                    .orElse(true);
        }
        return stockWitness == null ? evidence instanceof Transfer transfer && valid(transfer, observed)
            : evidence instanceof LearnedTransfer learned && valid(learned, observed);
    }

    private boolean valid(Source source) {
        if (batch != null) {
            return source != null && nextBatchSource().filter(source.point()::equals).isPresent()
                && source.revision() >= currentVisit().revision() && plannedState(source.point()).equals(source.state());
        }
        var grant = execution.request().grant();
        return source != null && Cells.inside(grant, source.point()) && source.state().block().equals(grant.crop())
            && !harvestedCells.contains(source.point()) && (reachedSource == null || reachedSource.equals(source.point()))
            && (selected == null || selected.point().equals(source.point()));
    }

    private Cells.State plannedState(Point point) {
        var source = currentVisit();
        return source.approach().equals(point) ? source.crop().orElseThrow() : source.adjacentCrop().orElseThrow().state();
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
            && report.change().map(change -> change.tick() >= pending.observed() && change.tick() <= observed).orElse(true)
            && (batch == null || report.ticket().source().entity().equals(readyDrop)
                && (report.held() == 0 || batch.permitsPickup(report, pending.position())));
    }

    private boolean valid(Inventory read, long observed) {
        if (batch != null) return read.scoped() && batch.corroborates(read.actor(), read.revision(), observed);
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
        if (!ready(condition.observed()) || !routeBound()
            || !(next() instanceof OrderedCursor.Condition next)
            || next.ordinal() != condition.ordinal() || next.guard().condition() != condition.fact()) return false;
        if (condition.fact() == Fact.PICKUP_APPROACH_REQUIRED) {
            return batch != null && next.guard().pickupContactConfirmed() == singleReturn()
                && harvested != null && harvested.change().orElseThrow().drops().stream()
                .filter(drop -> drop.item().equals(execution.request().grant().item())).findFirst()
                .filter(drop -> condition.contactedDrop().filter(drop.entity()::equals).isPresent()).isPresent();
        }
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
        var predicate = (OrderedCursor.Condition) next();
        boolean holds = switch (condition.fact()) {
            case MATURE -> observedRipe;
            case HOLDING -> holdsInventoriedStock();
            case SPACE -> condition.space().orElseThrow().space() > 0;
            case SOURCE_APPROACH_REQUIRED -> reachedSource == null;
            case PICKUP_APPROACH_REQUIRED -> {
                readyDrop = condition.contactedDrop().orElseThrow();
                yield predicate.guard().pickupContactConfirmed();
            }
            case CREDITED_STOCK_ON_TRIP -> batch.held() > 0;
        };
        latest = activeObservation = condition.observed();
        cursor.observe(predicate, holds);
    }

    private boolean holdsInventoriedStock() {
        return inventoried && (batch == null ? collected != null : batch.held() > 0);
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
                if (batch != null) examined++;
            }
            case MissingCrop missing -> {
                examined++;
                selected = null;
                observedRipe = false;
            }
            case Motion motion -> moved(motion.report());
            case Harvest harvest -> harvested(harvest.report());
            case Pickup pickup -> {
                if (batch == null) {
                    collected(pickup.report());
                    pickupPosition = result.action().position();
                } else {
                    pickedForBatch(pickup.report(), result.action().position());
                }
            }
            case Inventory observation -> {
                inventoried = true;
                if (batch != null) batchInventory = observation;
                else stockWitness = observation.scoped()
                    ? new LearnedDeposit.Witness(collected, observation.actor(), observation.revision(), latest) : null;
            }
            case Transfer transfer -> {
                var report = transfer.report();
                if (report.delivered() == 1) transfers.add(report);
                transferred(report.ticket(), report.outcome());
            }
            case LearnedTransfer transfer -> transferred(transfer.report().ticket().transfer(), transfer.report().outcome());
            case BatchTransfer transfer -> {
                batch.resolved(transfer.report());
                transferred(transfer.report().ticket().transfer(), transfer.report().outcome());
                batchInventory = null;
            }
            case Stopped stop -> stopped = stop;
        }
        if (stopped == null) {
            cursor.complete((OrderedCursor.Command) next());
            if (result.foldsReadGuard()) {
                var predicate = (OrderedCursor.Condition) next();
                boolean holds = predicate.guard().condition() == Fact.MATURE ? observedRipe : holdsInventoriedStock();
                cursor.observe(predicate, holds);
            }
        }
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
        if (singleReturn() && !reachedDestination) {
            visited++;
            examined = 0;
        }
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

    private void pickedForBatch(cc.execution.pickup.Contract.Report report, long position) {
        if (report.held() != 1) {
            fail(report.outcome() == cc.execution.pickup.Contract.Outcome.UNCERTAIN);
            return;
        }
        batch.picked(report, position);
        readyDrop = null;
        harvested = null;
        selected = null;
        inventoried = false;
        batchInventory = null;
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
