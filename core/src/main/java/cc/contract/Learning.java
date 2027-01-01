package cc.contract;

import cc.research.generationrequest.Contract.Format;

import cc.contract.Types.Ack;
import cc.contract.Types.Mode;
import cc.contract.Types.Scope;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Clock transitions shared by Root and the authoritative learning journal. */
public final class Learning {
    public static final int ORDINARY_TICKS = 400;
    public static final int SETTLEMENT_RESERVE = 120;
    public static final int SLOT_TICKS = 12_000;

    private Learning() {}

    public record Limits(long arrival, int waitTicks, int learnTicks, int deliveryTicks, long ancestorCutoff) {
        public Limits {
            if (arrival < 0 || arrival > Long.MAX_VALUE - 24_400 || ancestorCutoff <= arrival
                || waitTicks <= 0 || waitTicks > SLOT_TICKS || learnTicks <= 0 || learnTicks > SLOT_TICKS
                || deliveryTicks <= SETTLEMENT_RESERVE || deliveryTicks > ORDINARY_TICKS) {
                throw new IllegalArgumentException("learning limits");
            }
        }

        public long hardDeadline() {
            return arrival + waitTicks + learnTicks + deliveryTicks;
        }

        private long cutoff(Stage stage, long entry) {
            long own = switch (stage) {
                case WAIT_FOR_MODEL -> arrival + waitTicks;
                case LEARN -> entry + Math.min(learnTicks, hardDeadline() - entry);
                case DELIVER -> entry + Math.min(deliveryTicks, hardDeadline() - entry);
            };
            return Math.min(own, ancestorCutoff);
        }
    }

    /** A read-only native registry check for the learning profile. */
    public interface NativeWorld {
        boolean supportsDelivery(Tasks.Grant grant);
    }

    public enum Stage { WAIT_FOR_MODEL, LEARN, DELIVER }

    /** A later behavioral rejection links to a checked result. The old result stays checked. */
    public record Repair(UUID admission, UUID proof, UUID failure, String pin, long revision,
                         Rejection prior, int priorInput) {
        public Repair {
            Objects.requireNonNull(admission);
            Objects.requireNonNull(proof);
            Objects.requireNonNull(failure);
            Objects.requireNonNull(prior);
            if (!pin.matches("[0-9a-f]{64}") || revision != 2 || priorInput <= 0 || priorInput > 8192
                || admission.equals(failure)) throw new IllegalArgumentException("invalid repair origin");
        }

        public Charges charges() { return new Charges(1, priorInput, prior.bytes(), 4); }

        /** Operator authorization also binds the particular target and quantity. */
        public String permission(Tasks.Grant g, int quantity) {
            return String.join(" ", "v1", g.world().toString(), g.principal().toString(), g.actor().toString(),
                g.key(), g.source(), g.destination(), Integer.toString(quantity), admission.toString(),
                proof.toString(), failure.toString(), pin, Long.toString(revision));
        }
    }

    public record Attempt(Scope scope, UUID run, UUID trace, long epoch, long generation,
                          long revision, Tasks.Grant grant, int quantity, Limits limits, Optional<Repair> repair) {
        public Attempt(Scope scope, UUID run, UUID trace, long epoch, long generation,
                       long revision, Tasks.Grant grant, int quantity, Limits limits) {
            this(scope, run, trace, epoch, generation, revision, grant, quantity, limits, Optional.empty());
        }
        public Charges initial() {
            return repair.map(Repair::charges).orElseGet(() -> new Charges(0, 0, 0, 4));
        }

        public Attempt {
            Objects.requireNonNull(run);
            Objects.requireNonNull(trace);
            Objects.requireNonNull(limits);
            if (repair.filter(r -> run.equals(r.admission()) || run.equals(r.failure())).isPresent())
                throw new IllegalArgumentException("repair requires fresh run");
            if (scope.mode() != Mode.PRODUCTION || !scope.world().equals(grant.world())
                || !scope.principal().equals(grant.principal()) || epoch < 0 || generation < 1 || revision != 1
                || quantity < 1 || quantity > 8 || quantity > grant.width() * grant.depth()) {
                throw new IllegalArgumentException("learning attempt");
            }
        }

        public LearnedExecution.Request request() {
            return new LearnedExecution.Request(scope, run, trace, epoch, generation, revision, grant, quantity);
        }

        public boolean matches(Ack acknowledgement, long position) {
            return request().matches(acknowledgement, position);
        }
    }

    public record Charges(int calls, int inputBytes, int outputBytes, int remainingFixtures) {
        public Charges {
            if (calls < 0 || calls > 2 || inputBytes < 0 || inputBytes > calls * 8_192
                || outputBytes < 0 || outputBytes > Math.min(6_144, calls * 4_096)
                || remainingFixtures < 0 || remainingFixtures > 4) {
                throw new IllegalArgumentException("learning charges");
            }
        }

        boolean keeps(Charges previous) {
            return calls >= previous.calls && inputBytes >= previous.inputBytes && outputBytes >= previous.outputBytes;
        }
    }

    public record Preparation(Attempt attempt, Stage stage, UUID proof, long observed,
                              long previousCutoff, Charges charges) {
        public Preparation {
            Objects.requireNonNull(attempt);
            Objects.requireNonNull(stage);
            Objects.requireNonNull(proof);
            Objects.requireNonNull(charges);
            if (observed < attempt.limits().arrival() || observed > previousCutoff
                || previousCutoff > Math.min(attempt.limits().hardDeadline(), attempt.limits().ancestorCutoff())) {
                throw new IllegalArgumentException("learning observation outside prior window");
            }
        }

        public long position() {
            return 2L * stage.ordinal() + 1;
        }

        public boolean follows(Activation previous) {
            if (previous == null) {
                long workCutoff = attempt.limits().arrival() + ORDINARY_TICKS - SETTLEMENT_RESERVE;
                return stage == Stage.WAIT_FOR_MODEL && previousCutoff == Math.min(workCutoff - 1,
                    Math.min(attempt.limits().hardDeadline(), attempt.limits().ancestorCutoff()))
                    && charges.equals(attempt.initial());
            }
            var prior = previous.preparation();
            return attempt.equals(prior.attempt()) && stage.ordinal() == prior.stage().ordinal() + 1
                && !proof.equals(prior.proof()) && observed >= previous.entry() && previousCutoff == previous.cutoff()
                && charges.keeps(prior.charges()) && (stage == Stage.LEARN
                    ? charges.equals(prior.charges())
                    : charges.calls() > 0 && charges.remainingFixtures() == 0);
        }

        public Optional<Activation> confirm(Ack acknowledgement, long turn) {
            if (!attempt.matches(acknowledgement, position()) || turn < observed || turn > previousCutoff) {
                return Optional.empty();
            }
            long cutoff = attempt.limits().cutoff(stage, turn);
            int reserve = stage == Stage.DELIVER ? SETTLEMENT_RESERVE : 0;
            return cutoff - turn > reserve ? Optional.of(new Activation(this, turn, cutoff)) : Optional.empty();
        }
    }

    public record Activation(Preparation preparation, long entry, long cutoff) {
        public Activation {
            if (entry < preparation.observed() || entry > preparation.previousCutoff()
                || cutoff != preparation.attempt().limits().cutoff(preparation.stage(), entry)
                || cutoff - entry <= (preparation.stage() == Stage.DELIVER ? SETTLEMENT_RESERVE : 0)) {
                throw new IllegalArgumentException("invalid learning activation");
            }
        }

        public long position() {
            return preparation.position() + 1;
        }
    }

    public interface Coordinator {
        Optional<Trial> claim(Activation activation, Result result, Ack confirmation, long tick);
        boolean held(Trial trial);
        boolean release(Trial trial);
        boolean claim(LearnedWork work);
        boolean held(LearnedWork work);
        boolean release(LearnedWork work);
    }

    /** One live claim bound to the exact checked result and confirmed delivery activation. */
    public record Trial(Activation activation, UUID lease, String responseDigest, long observed)
            implements LearnedExecution {
        public Trial {
            Objects.requireNonNull(lease);
            Objects.requireNonNull(responseDigest);
            var attempt = activation.preparation().attempt();
            if (activation.preparation().stage() != Stage.DELIVER || !responseDigest.matches("[0-9a-f]{64}")
                || observed < activation.entry() || observed >= activation.cutoff() - SETTLEMENT_RESERVE
                || lease.equals(attempt.run()) || lease.equals(attempt.trace())
                || lease.equals(activation.preparation().proof())) {
                throw new IllegalArgumentException("learned delivery claim");
            }
        }

        public Attempt attempt() { return activation.preparation().attempt(); }
        @Override public LearnedExecution.Window executionWindow() { return LearnedExecution.Window.trial(activation); }
        @Override public UUID proof() { return activation.preparation().proof(); }

        public boolean binds(Result checked) {
            var prepared = activation.preparation();
            return checked.checked() && checked.call().attempt().equals(attempt())
                && prepared.previousCutoff() == checked.call().window().cutoff()
                && prepared.observed() >= checked.observed() && prepared.charges().equals(checked.charges())
                && prepared.proof().equals(checked.proof()) && responseDigest.equals(checked.responseDigest());
        }

        public boolean permits(Ack acknowledgement, long tick) {
            return attempt().matches(acknowledgement, position()) && tick >= observed && tick < workEnd();
        }
    }

    public record Rejection(UUID firstCall, String digest, int bytes) {
        public Rejection {
            Objects.requireNonNull(firstCall);
            if (!digest.matches("[0-9a-f]{64}") || bytes < 0 || bytes > 4_096) {
                throw new IllegalArgumentException("model rejection evidence");
            }
        }
    }

    public record Call(Activation window, UUID id, int number, long observed, int inputBytes,
                       String inputDigest, Optional<Rejection> rejected, Format format) {
        public Call(Activation window, UUID id, int number, long observed, int inputBytes,
                    String inputDigest, Optional<Rejection> rejected) {
            this(window, id, number, observed, inputBytes, inputDigest, rejected, Format.SEQUENTIAL);
        }

        public Call {
            Objects.requireNonNull(id);
            Objects.requireNonNull(rejected);
            var origin = window.preparation().attempt().repair();
            if (origin.isPresent() && (number != 2 || format != Format.SEQUENTIAL
                || !rejected.equals(origin.map(Repair::prior)))) throw new IllegalArgumentException("unbound repair call");
            Objects.requireNonNull(format);
            if (window.preparation().stage() != Stage.LEARN || (number != 1 && number != 2)
                || observed < window.entry() || observed > window.cutoff() || inputBytes < 1 || inputBytes > 8_192
                || !inputDigest.matches("[0-9a-f]{64}") || rejected.isPresent() != (number == 2)
                || rejected.filter(evidence -> evidence.firstCall().equals(id)).isPresent()) {
                throw new IllegalArgumentException("model call intent");
            }
        }

        public Attempt attempt() { return window.preparation().attempt(); }
        public long position() { return 6L + number; }

        public boolean permits(Ack acknowledgement, long turn, byte[] input) {
            return attempt().matches(acknowledgement, position()) && turn >= observed && turn <= window.cutoff()
                && input.length == inputBytes && digest(input).equals(inputDigest);
        }
    }

    /** Verified Research output. Only a subsequent native trial can lead to admission. */
    public record Result(Call call, UUID proof, long observed, String response, boolean checked, Charges charges) {
        public Result {
            Objects.requireNonNull(proof);
            Objects.requireNonNull(response);
            if (observed < call.observed() || observed > call.window().cutoff()
                || !StandardCharsets.UTF_8.newEncoder().canEncode(response)
                || response.getBytes(StandardCharsets.UTF_8).length > 4_096
                || charges.calls() != call.number() || charges.remainingFixtures() != (checked ? 0 : 4)) {
                throw new IllegalArgumentException("model result evidence");
            }
        }

        public long position() { return 8L + call.number(); }

        public String responseDigest() { return digest(response.getBytes(StandardCharsets.UTF_8)); }

        public int responseBytes() { return response.getBytes(StandardCharsets.UTF_8).length; }
    }

    public static String digest(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException(missing);
        }
    }
}
