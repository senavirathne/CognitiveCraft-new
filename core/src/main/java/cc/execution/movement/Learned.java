package cc.execution.movement;

import cc.contract.Cells;
import cc.contract.LearnedTrial;
import cc.contract.Learning;
import cc.contract.LearnedExecution;
import cc.contract.Tasks;
import cc.contract.Tasks.Point;
import cc.contract.Types.Ack;
import cc.contract.Types.PrincipalSource;
import cc.execution.deposit.BatchDeposit;
import cc.execution.deposit.LearnedDeposit;
import cc.execution.targetlookup.Contract.Scan;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static cc.execution.movement.Contract.*;

/** Navigation in a confirmed learning delivery phase uses explicitly bound source and chest approaches. */
public final class Learned {
    private static final double PICKUP_APPROACH = .20;
    private static final double PICKUP_REST = .25;
    private static final double PAIRED_PICKUP_APPROACH = .08;
    private static final double PAIRED_PICKUP_REST = .10;

    public enum Purpose { SOURCE, DESTINATION }

    /** A measured stance inside the physical pickup reach of both source cells. */
    public enum PickupStance {
        CENTERED(0), TOWARD_FIRST(-.4375), TOWARD_SECOND(.4375);

        private final double offset;

        PickupStance(double offset) { this.offset = offset; }

        public PickupStance reversed() {
            return switch (this) {
                case CENTERED -> CENTERED;
                case TOWARD_FIRST -> TOWARD_SECOND;
                case TOWARD_SECOND -> TOWARD_FIRST;
            };
        }
    }

    public record AdjacentCrop(Point point, Cells.State state, Optional<PickupStance> pickupStance) {
        public AdjacentCrop(Point point, Cells.State state) {
            this(point, state, Optional.empty());
        }

        public AdjacentCrop {
            Objects.requireNonNull(point);
            Objects.requireNonNull(state);
            Objects.requireNonNull(pickupStance);
        }

        private double stanceFraction() {
            return .5 + pickupStance.map(stance -> stance.offset).orElse(0.0);
        }
    }

    public record Target(Purpose purpose, Point approach, long revision, Optional<Cells.State> crop,
                         Optional<AdjacentCrop> adjacentCrop) {
        public Target(Purpose purpose, Point approach, long revision, Optional<Cells.State> crop) {
            this(purpose, approach, revision, crop, Optional.empty());
        }

        public Target {
            Objects.requireNonNull(purpose);
            Objects.requireNonNull(approach);
            Objects.requireNonNull(crop);
            Objects.requireNonNull(adjacentCrop);
            if (revision < 0 || crop.isPresent() != (purpose == Purpose.SOURCE)
                || adjacentCrop.filter(other -> purpose != Purpose.SOURCE || !adjacent(approach, other.point())).isPresent()) {
                throw new IllegalArgumentException("movement target evidence");
            }
        }

        private static boolean adjacent(Point first, Point second) {
            return first.y() == second.y() && Math.abs((long) first.x() - second.x())
                + Math.abs((long) first.z() - second.z()) == 1;
        }

        public Optional<PickupStance> pickupStance() {
            return adjacentCrop.flatMap(AdjacentCrop::pickupStance);
        }

        public double standingX() {
            return approach.x() + .5 + adjacentCrop
                .map(other -> (other.point().x() - approach.x()) * other.stanceFraction()).orElse(0.0);
        }

        public double standingZ() {
            return approach.z() + .5 + adjacentCrop
                .map(other -> (other.point().z() - approach.z()) * other.stanceFraction()).orElse(0.0);
        }

        boolean belongsTo(Tasks.Grant grant) {
            if (purpose == Purpose.SOURCE) {
                return Cells.inside(grant, approach) && crop.orElseThrow().block().equals(grant.crop())
                    && adjacentCrop.filter(other -> !Cells.inside(grant, other.point())
                        || !other.state().block().equals(grant.crop())).isEmpty();
            }
            return adjacent(approach, grant.target());
        }
    }

    public record Intent(LearnedExecution.Window executionWindow, Tasks.Read read, Target target, UUID operation,
                         int ordinal, int precedingAttempts, double previousTravel, boolean effectReach,
                         boolean sourceBraking) {
        public Intent(LearnedExecution.Window window, Tasks.Read read, Target target, UUID operation,
                      int ordinal, int precedingAttempts, double previousTravel, boolean effectReach) {
            this(window, read, target, operation, ordinal, precedingAttempts, previousTravel, effectReach, false);
        }

        public Intent(Learning.Activation window, Tasks.Read read, Target target, UUID operation,
                      int ordinal, int precedingAttempts, double previousTravel) {
            this(window, read, target, operation, ordinal, precedingAttempts, previousTravel, false);
        }

        public Intent(Learning.Activation window, Tasks.Read read, Target target, UUID operation,
                      int ordinal, int precedingAttempts, double previousTravel, boolean effectReach) {
            this(LearnedExecution.Window.trial(window), read, target, operation, ordinal,
                precedingAttempts, previousTravel, effectReach);
        }

        public Learning.Activation window() { return executionWindow.activation().orElseThrow(); }

        public Intent {
            Objects.requireNonNull(operation);
            var context = read.context();
            var attempt = executionWindow.request();
            if (!read.grant().equals(attempt.grant()) || read.quantity() != attempt.quantity()
                || !context.scope().equals(attempt.scope()) || !context.run().equals(attempt.run())
                || context.epoch() != attempt.epoch() || context.generation() != attempt.generation()
                || context.budget().start() != executionWindow.entry() || context.deadline() != executionWindow.cutoff()
                || context.budget().reserve() != Learning.SETTLEMENT_RESERVE
                || !target.belongsTo(attempt.grant()) || sourceBraking && (!effectReach || target.purpose() != Purpose.SOURCE)
                || target.adjacentCrop().isPresent() && !sourceBraking
                || ordinal < 1 || ordinal > 256
                || precedingAttempts < 0 || precedingAttempts >= 32
                || !(previousTravel >= 0 && previousTravel <= 32)
                || operation.equals(attempt.run()) || operation.equals(attempt.trace())
                || executionWindow.activation().filter(active -> operation.equals(active.preparation().proof())).isPresent()) {
                throw new IllegalArgumentException("learned movement intent");
            }
        }

        private boolean alreadyInReach(Position at) {
            if (!at.reached(target.approach())) return false;
            if (target.purpose() == Purpose.SOURCE) {
                double approach = target.pickupStance().isPresent() ? PAIRED_PICKUP_APPROACH : PICKUP_APPROACH;
                return !effectReach || sourceOffset(at) <= approach;
            }
            return LearnedDeposit.inReach(read.grant().target(), at.x(), at.y(), at.z());
        }

        public boolean reached(Position at) {
            return effectReach ? alreadyInReach(at) : at.reached(target.approach());
        }

        public boolean settled(Position at) {
            double rest = target.pickupStance().isPresent() ? PAIRED_PICKUP_REST : PICKUP_REST;
            return sourceBraking ? at.reached(target.approach()) && sourceOffset(at) <= rest : reached(at);
        }

        private double sourceOffset(Position at) {
            return Math.hypot(at.x() - target.standingX(), at.z() - target.standingZ());
        }

        public long sequence() { return 10L + 2L * ordinal; }
        public long workEnd() { return executionWindow.cutoff() - Learning.SETTLEMENT_RESERVE; }

        private boolean permits(Ack acknowledgement, long tick) {
            return executionWindow.request().matches(acknowledgement, sequence())
                && tick >= read.context().tick() && tick < workEnd();
        }
    }

    /** The authoritative writer returns the exact intent with its matched publication result. */
    public record Confirmation(Intent intent, Ack acknowledgement) {
        public Confirmation {
            Objects.requireNonNull(intent);
            Objects.requireNonNull(acknowledgement);
        }

        public boolean permits(Intent expected, long tick) {
            return intent.equals(expected) && intent.permits(acknowledgement, tick);
        }
    }

    public enum PickupContact { IN_REACH, WAITING, UNAVAILABLE }

    public interface NativeWorld extends Learning.NativeWorld {
        /** Zero means the native delay has not been established for this world. */
        default int freshDropPickupDelayTicks() { return 0; }

        default PickupContact pickupContact(cc.execution.pickup.Contract.Carrier carrier,
                                            cc.execution.pickup.Contract.Ticket pickup) {
            return PickupContact.UNAVAILABLE;
        }

        default Optional<Runnable> holdForConfirmedPickup(cc.execution.pickup.Contract.Carrier carrier,
                                                           long remaining, BooleanSupplier current) {
            return Optional.empty();
        }

        Optional<Target> destinationApproach(Tasks.Read read);
        default Optional<BatchRoute.Evidence> batchEvidence(Tasks.Read read, Scan field) {
            return Optional.empty();
        }
        default Optional<BatchRoute.Evidence> batchEvidence(Tasks.Read read, Scan field, boolean checkedStances) {
            var available = batchEvidence(read, field);
            if (!checkedStances) return available;
            return available.map(evidence -> new BatchRoute.Evidence(evidence.field(), evidence.actorSpace(),
                evidence.sources().stream().filter(target -> target.adjacentCrop().isEmpty()
                    || target.pickupStance().isPresent()).toList()));
        }

        default java.util.Map<BatchRoute.Leg, BatchRoute.MotionEstimate> batchMotionEstimates(
                BatchRoute.Evidence evidence, Target destination) {
            return java.util.Map.of();
        }

        Optional<Navigator> learnedNavigation(Confirmation confirmed, long tick, BooleanSupplier current);
        /** Same-turn observation only. A previous transfer never authorizes a new effect. */
        default Optional<cc.execution.inventoryread.Contract.Result> afterTransfer(
                Tasks.Read read, String pin, BooleanSupplier current) {
            return Optional.empty();
        }

        Optional<LearnedTrial.Inventory> learnedInventory(Tasks.Read read, BooleanSupplier current);
        default Optional<LearnedDeposit.Destination> bindLearnedDeposit(
                LearnedDeposit.Ticket ticket, PrincipalSource source) {
            return Optional.empty();
        }
        default Optional<BatchDeposit.Destination> bindBatchDeposit(
                BatchDeposit.Ticket ticket, PrincipalSource source) {
            return Optional.empty();
        }
    }

    /** Bound on the native host turn. No independently owned navigation may be active. */
    public interface Presence extends Navigator {
        boolean still();
    }

    public interface ManagedNavigator extends Presence {
        default boolean waitingForNativeOwner() { return false; }
        /** Update the owned native approach and report whether its current motion permits stopping. */
        default boolean prepareLanding(Position at) { return true; }
        boolean retainArrival();
        boolean arrivalHeld();
        default long remainingArrivalTicks() { return 0; }
        void release();
    }

    public record Report(Intent intent, Outcome outcome, List<Position> samples, int workSamples, boolean stopped,
                         boolean alreadyPresent, boolean reachedWhileBraking, long nativeWaitSince) {
        public Report(Intent intent, Outcome outcome, List<Position> samples, int workSamples, boolean stopped,
                      boolean alreadyPresent, boolean reachedWhileBraking) {
            this(intent, outcome, samples, workSamples, stopped, alreadyPresent, reachedWhileBraking, -1);
        }

        public Report(Intent intent, Outcome outcome, List<Position> samples, int workSamples, boolean stopped) {
            this(intent, outcome, samples, workSamples, stopped, false, false);
        }

        public Report(Intent intent, Outcome outcome, List<Position> samples, int workSamples, boolean stopped,
                      boolean alreadyPresent) {
            this(intent, outcome, samples, workSamples, stopped, alreadyPresent, false);
        }

        public Report {
            Objects.requireNonNull(outcome);
            samples = List.copyOf(samples);
            if (nativeWaitSince < -1 || nativeWaitSince >= 0
                && (nativeWaitSince < intent.read().context().tick() || nativeWaitSince >= intent.workEnd())) {
                throw new IllegalArgumentException("invalid native owner wait");
            }
            if (reachedWhileBraking && (alreadyPresent || !intent.effectReach() || !stopped
                || samples.isEmpty() || outcome != Outcome.ARRIVED)) {
                throw new IllegalArgumentException("invalid arrival during braking");
            }
            if (alreadyPresent) {
                validatePresence(intent, outcome, samples, workSamples, stopped, nativeWaitSince);
            } else if (samples.isEmpty()) {
                if (workSamples != -1 || stopped || outcome == Outcome.ARRIVED || outcome == Outcome.ARMED) {
                    throw new IllegalArgumentException("missing learned movement observations");
                }
            } else {
                validateSamples(intent, outcome, samples, workSamples, stopped, reachedWhileBraking, nativeWaitSince);
            }
        }

        public double travel() { return Contract.Report.travel(samples); }

        public boolean observedBy(long tick) {
            if (nativeWaitSince >= 0) {
                if (tick < nativeWaitSince) return false;
                if (samples.isEmpty() && outcome == Outcome.TIMEOUT) {
                    return tick >= Motion.legEnd(nativeWaitSince, intent.workEnd());
                }
            }
            return samples.isEmpty() || samples.getLast().tick() <= tick;
        }

        private static void validatePresence(Intent intent, Outcome outcome, List<Position> path,
                                             int work, boolean stopped, long nativeWaitSince) {
            if (outcome != Outcome.ARRIVED || stopped || work != Motion.PRESENCE_SAMPLES || path.size() != work) {
                throw new IllegalArgumentException("invalid learned presence outcome");
            }
            var first = path.getFirst();
            if (first.tick() < intent.read().context().tick() || path.getLast().tick() >= intent.workEnd()
                || !intent.alreadyInReach(first) || nativeWaitSince >= 0 && (first.tick() <= nativeWaitSince
                    || path.getLast().tick() >= Motion.legEnd(nativeWaitSince, intent.workEnd()))) {
                throw new IllegalArgumentException("presence outside learned work");
            }
            for (int i = 1; i < path.size(); i++) {
                var at = path.get(i);
                if (at.tick() != first.tick() + i || first.distance(at) != 0) {
                    throw new IllegalArgumentException("unsettled learned presence");
                }
            }
        }

        private static void validateSamples(Intent intent, Outcome outcome, List<Position> path,
                                            int work, boolean stopped, boolean reachedWhileBraking,
                                            long nativeWaitSince) {
            int cleanup = path.size() - work;
            long first = path.getFirst().tick();
            if (work < 1 || work > 41 || cleanup < 0 || cleanup > 20 || !stopped && cleanup != 0
                || first < intent.read().context().tick() || first >= intent.workEnd()
                || outcome == Outcome.DENIED || outcome == Outcome.ARMED) {
                throw new IllegalArgumentException("invalid learned movement samples");
            }
            for (int index = 0; index < path.size(); index++) {
                var sample = path.get(index);
                if (sample.tick() != first + index || sample.tick() > intent.workEnd() + (index < work ? 0 : 20)) {
                    throw new IllegalArgumentException("nonconsecutive learned movement");
                }
                if (outcome != Outcome.UNCERTAIN && index > 0 && sample.distance(path.get(index - 1)) > 1) {
                    throw new IllegalArgumentException("unverified learned displacement");
                }
            }
            long legCutoff = Motion.legEnd(nativeWaitSince < 0 ? first : nativeWaitSince, intent.workEnd());
            var lastWork = path.get(work - 1);
            if (nativeWaitSince >= 0 && (first <= nativeWaitSince || lastWork.tick() > legCutoff)) {
                throw new IllegalArgumentException("movement outside original leg");
            }
            if (outcome == Outcome.UNCERTAIN) return;
            if (Contract.Report.travel(path) > 32 - intent.previousTravel()
                || !stopped && (work != 1 || outcome != Outcome.BLOCKED)
                || stopped && (cleanup < 2 || path.getLast().distance(path.get(path.size() - 3)) != 0
                    || path.getLast().distance(path.get(path.size() - 2)) != 0)) {
                throw new IllegalArgumentException("unverified learned movement stop");
            }
            boolean timelyArrival = reachedWhileBraking
                ? !intent.reached(lastWork) && brakingArrival(intent, path, work, legCutoff)
                : intent.reached(lastWork);
            if (outcome == Outcome.ARRIVED && (work < 2 || intent.reached(path.getFirst())
                || !timelyArrival || !intent.settled(path.getLast()))
                || outcome == Outcome.TIMEOUT && lastWork.tick() != legCutoff) {
                throw new IllegalArgumentException("unverified learned movement outcome");
            }
        }

        private static boolean brakingArrival(Intent intent, List<Position> path, int work, long legCutoff) {
            for (int i = path.size() - 1; i >= work; i--) {
                var sample = path.get(i);
                if (!intent.settled(sample)) return false;
                if (intent.reached(sample) && sample.tick() <= legCutoff && sample.tick() < intent.workEnd()) return true;
            }
            return false;
        }
    }

    private final Intent intent;
    private final Motion<Report> motion;
    private final ManagedNavigator managed;

    public Learned(Intent intent, Confirmation confirmed, long tick, Navigator navigator) {
        if (!confirmed.permits(intent, tick)) throw new IllegalArgumentException("unconfirmed learned movement");
        this.intent = intent;
        var observer = navigator instanceof Presence presence ? presence : null;
        managed = navigator instanceof ManagedNavigator holder ? holder : null;
        motion = new Motion<>(intent.target().approach(), tick, intent.workEnd(), intent.workEnd() + 20,
            navigator, intent.precedingAttempts(), intent.previousTravel(), intent::reached, intent::settled,
            observer == null ? position -> false : intent::alreadyInReach, observer == null ? () -> false : observer::still,
            managed == null ? () -> false : managed::waitingForNativeOwner,
            managed == null ? position -> true : managed::prepareLanding, intent.effectReach(), this::report);
    }

    private Report report(Outcome outcome, List<Position> samples, int work, boolean stopped) {
        boolean arrived = outcome == Outcome.ARRIVED;
        return new Report(intent, outcome, samples, work, stopped, arrived && !stopped,
            arrived && stopped && !intent.reached(samples.get(work - 1)), motion.nativeWaitSince());
    }

    public Optional<Report> advance(long tick, boolean authorized) {
        return settled(motion.advance(tick, authorized));
    }

    public Optional<Report> requestStop(long tick) {
        return settled(motion.requestStop(tick));
    }

    public Report cancel(long tick) {
        try {
            return motion.cancel(tick);
        } finally {
            releaseReservation();
        }
    }

    public boolean retainArrival() {
        return managed == null || managed.retainArrival();
    }

    public boolean arrivalHeld() {
        return managed == null || managed.arrivalHeld();
    }

    public Optional<Position> retainedPosition(long tick) {
        if (managed == null || !managed.arrivalHeld()) return Optional.empty();
        var position = managed.position(tick);
        return position != null && position.tick() == tick && intent.settled(position)
            ? Optional.of(position) : Optional.empty();
    }

    public long remainingArrivalTicks(long tick) {
        if (retainedPosition(tick).isEmpty()) return 0;
        return managed.remainingArrivalTicks();
    }

    public void releaseReservation() {
        if (managed != null) managed.release();
    }

    private Optional<Report> settled(Optional<Report> result) {
        if (result.filter(report -> report.outcome() != Outcome.ARRIVED).isPresent()) releaseReservation();
        return result;
    }
}
