package cc.contract;

import cc.contract.Types.Ack;
import cc.contract.Types.Mode;
import cc.contract.Types.Scope;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Authority for a single native execution, shared by trial and ordinary work. */
public sealed interface LearnedExecution permits Learning.Trial, LearnedWork {
    Window executionWindow();
    UUID lease();
    UUID proof();
    String responseDigest();
    long observed();

    default Request request() { return executionWindow().request(); }
    default long position() { return 11; }
    default long workEnd() { return executionWindow().workEnd(); }

    record Request(Scope scope, UUID run, UUID trace, long epoch, long generation, long revision,
                   Tasks.Grant grant, int quantity) {
        public Request {
            Objects.requireNonNull(run);
            Objects.requireNonNull(trace);
            if (scope.mode() != Mode.PRODUCTION || !scope.world().equals(grant.world())
                || !scope.principal().equals(grant.principal()) || epoch < 0 || generation < 1 || revision != 1
                || quantity < 1 || quantity > 8 || quantity > grant.width() * grant.depth()) {
                throw new IllegalArgumentException("learned execution request");
            }
        }

        public boolean matches(Ack acknowledgement, long position) {
            return acknowledgement != null && acknowledgement.committed() && run.equals(acknowledgement.run())
                && scope.equals(acknowledgement.scope()) && epoch == acknowledgement.epoch()
                && generation == acknowledgement.generation() && revision == acknowledgement.revision()
                && revision == acknowledgement.expectedRevision() && position == acknowledgement.sequence();
        }
    }

    record Window(Request request, long entry, long cutoff, Optional<Learning.Activation> activation) {
        public Window {
            Objects.requireNonNull(request);
            Objects.requireNonNull(activation);
            if (entry < 0 || cutoff <= entry || cutoff - entry <= Learning.SETTLEMENT_RESERVE
                || cutoff - entry > Learning.ORDINARY_TICKS) {
                throw new IllegalArgumentException("learned execution window");
            }
            if (activation.isPresent()) {
                var active = activation.orElseThrow();
                if (entry != active.entry() || cutoff != active.cutoff()
                    || active.preparation().stage() != Learning.Stage.DELIVER
                    || !request.equals(active.preparation().attempt().request())) {
                    throw new IllegalArgumentException("trial window mismatch");
                }
            }
        }

        public static Window trial(Learning.Activation activation) {
            return new Window(activation.preparation().attempt().request(), activation.entry(), activation.cutoff(),
                Optional.of(activation));
        }

        public long workEnd() { return cutoff - Learning.SETTLEMENT_RESERVE; }
    }
}
