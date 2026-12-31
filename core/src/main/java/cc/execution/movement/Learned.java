package cc.execution.movement;

import cc.contract.Cells;
import cc.contract.LearnedTrial;
import cc.contract.Learning;
import cc.contract.LearnedExecution;
import cc.contract.Tasks;
import cc.contract.Tasks.Point;
import cc.contract.Types.Ack;
import cc.contract.Types.PrincipalSource;
import cc.execution.deposit.LearnedDeposit;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static cc.execution.movement.Contract.*;

/** Navigation in a confirmed learning delivery phase uses explicitly bound source and chest approaches. */
public final class Learned {
    public enum Purpose { SOURCE, DESTINATION }

    public record Target(Purpose purpose, Point approach, long revision, Optional<Cells.State> crop) {
        public Target {
            Objects.requireNonNull(purpose);
            Objects.requireNonNull(approach);
            Objects.requireNonNull(crop);
            if (revision < 0 || crop.isPresent() != (purpose == Purpose.SOURCE)) {
                throw new IllegalArgumentException("movement target evidence");
            }
        }

        boolean belongsTo(Tasks.Grant grant) {
            return purpose == Purpose.SOURCE
                ? Cells.inside(grant, approach) && crop.orElseThrow().block().equals(grant.crop())
                : approach.y() == grant.target().y()
                    && Math.abs((long) approach.x() - grant.target().x())
                    + Math.abs((long) approach.z() - grant.target().z()) == 1;
        }
    }

    public record Intent(LearnedExecution.Window executionWindow, Tasks.Read read, Target target, UUID operation,
                         int ordinal, int precedingAttempts, double previousTravel, boolean effectReach) {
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
                || !target.belongsTo(attempt.grant()) || effectReach && target.purpose() != Purpose.DESTINATION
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
            if (target.purpose() == Purpose.SOURCE) return true;
            return LearnedDeposit.inReach(read.grant().target(), at.x(), at.y(), at.z());
        }

        private boolean reached(Position at) {
            return effectReach ? alreadyInReach(at) : at.reached(target.approach());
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

    public interface NativeWorld extends Learning.NativeWorld {
        Optional<Target> destinationApproach(Tasks.Read read);
        Optional<Navigator> learnedNavigation(Confirmation confirmed, long tick, BooleanSupplier current);
        Optional<LearnedTrial.Inventory> learnedInventory(Tasks.Read read, BooleanSupplier current);
        default Optional<LearnedDeposit.Destination> bindLearnedDeposit(
                LearnedDeposit.Ticket ticket, PrincipalSource source) {
            return Optional.empty();
        }
    }

    /** Bound on the native host turn. No independently owned navigation may be active. */
    public interface Presence extends Navigator {
        boolean still();
    }

    public interface ManagedNavigator extends Presence {
        boolean retainArrival();
        boolean arrivalHeld();
        void release();
    }

    public record Report(Intent intent, Outcome outcome, List<Position> samples, int workSamples, boolean stopped,
                         boolean alreadyPresent, boolean reachedWhileBraking) {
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
            if (reachedWhileBraking && (alreadyPresent || !intent.effectReach() || !stopped
                || samples.isEmpty() || outcome != Outcome.ARRIVED)) {
                throw new IllegalArgumentException("invalid arrival during braking");
            }
            if (alreadyPresent) {
                validatePresence(intent, outcome, samples, workSamples, stopped);
            } else if (samples.isEmpty()) {
                if (workSamples != -1 || stopped || outcome == Outcome.ARRIVED || outcome == Outcome.ARMED) {
                    throw new IllegalArgumentException("missing learned movement observations");
                }
            } else {
                validateSamples(intent, outcome, samples, workSamples, stopped, reachedWhileBraking);
            }
        }

        public double travel() { return Contract.Report.travel(samples); }

        private static void validatePresence(Intent intent, Outcome outcome, List<Position> path,
                                             int work, boolean stopped) {
            if (outcome != Outcome.ARRIVED || stopped || work != Motion.PRESENCE_SAMPLES || path.size() != work) {
                throw new IllegalArgumentException("invalid learned presence outcome");
            }
            var first = path.getFirst();
            if (first.tick() < intent.read().context().tick() || path.getLast().tick() >= intent.workEnd()
                || !intent.alreadyInReach(first)) {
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
                                            int work, boolean stopped, boolean reachedWhileBraking) {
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
            if (outcome == Outcome.UNCERTAIN) return;
            if (Contract.Report.travel(path) > 32 - intent.previousTravel()
                || !stopped && (work != 1 || outcome != Outcome.BLOCKED)
                || stopped && (cleanup < 2 || path.getLast().distance(path.get(path.size() - 3)) != 0
                    || path.getLast().distance(path.get(path.size() - 2)) != 0)) {
                throw new IllegalArgumentException("unverified learned movement stop");
            }
            var lastWork = path.get(work - 1);
            boolean timelyArrival = reachedWhileBraking
                ? !intent.reached(lastWork) && brakingArrival(intent, path, work)
                : intent.reached(lastWork);
            if (outcome == Outcome.ARRIVED && (work < 2 || intent.reached(path.getFirst())
                || !timelyArrival || !intent.reached(path.getLast()))
                || outcome == Outcome.TIMEOUT && lastWork.tick() != Math.min(first + 40, intent.workEnd())) {
                throw new IllegalArgumentException("unverified learned movement outcome");
            }
        }

        private static boolean brakingArrival(Intent intent, List<Position> path, int work) {
            long legCutoff = path.getFirst().tick() + 40;
            for (int i = path.size() - 1; i >= work; i--) {
                var sample = path.get(i);
                if (!intent.reached(sample)) return false;
                if (sample.tick() <= legCutoff && sample.tick() < intent.workEnd()) return true;
            }
            return false;
        }
    }

    private final Motion<Report> motion;
    private final ManagedNavigator managed;

    public Learned(Intent intent, Confirmation confirmed, long tick, Navigator navigator) {
        if (!confirmed.permits(intent, tick)) throw new IllegalArgumentException("unconfirmed learned movement");
        var observer = navigator instanceof Presence presence ? presence : null;
        managed = navigator instanceof ManagedNavigator holder ? holder : null;
        motion = new Motion<>(intent.target().approach(), tick, intent.workEnd(), intent.workEnd() + 20,
            navigator, intent.precedingAttempts(), intent.previousTravel(), intent::reached,
            observer == null ? position -> false : intent::alreadyInReach, observer == null ? () -> false : observer::still,
            intent.effectReach(), (outcome, samples, work, stopped) -> {
                boolean arrived = outcome == Outcome.ARRIVED;
                return new Report(intent, outcome, samples, work, stopped, arrived && !stopped,
                    arrived && stopped && !intent.reached(samples.get(work - 1)));
            });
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

    public void releaseReservation() {
        if (managed != null) managed.release();
    }

    private Optional<Report> settled(Optional<Report> result) {
        if (result.filter(report -> report.outcome() != Outcome.ARRIVED).isPresent()) releaseReservation();
        return result;
    }
}
