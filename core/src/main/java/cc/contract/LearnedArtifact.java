package cc.contract;

import cc.contract.Types.Mode;
import cc.research.generationrequest.Contract.Candidate;
import cc.research.generationrequest.Contract.Guard;
import cc.research.generationrequest.Contract.Instruction;
import cc.research.generationrequest.Contract.Operation;
import cc.research.generationrequest.Contract.Repeat;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/** A verified portable body and its exact native dependencies, independent of physical bindings. */
public record LearnedArtifact(Lookup.Key key, UUID firstTrial, UUID checkedProof,
                              Lookup.Body body, List<Lookup.Body> closure) {
    private static final int IR = 1;
    public static final int RUNTIME = 2;

    public LearnedArtifact {
        Objects.requireNonNull(firstTrial);
        Objects.requireNonNull(checkedProof);
        closure = List.copyOf(closure);
        if (firstTrial.equals(checkedProof) || key.scope().mode() != Mode.PRODUCTION || !body.capability().equals(key.capability())
            || body.ir() != IR || body.runtime() != RUNTIME
            || closure.stream().anyMatch(dependency -> !dependency.capability().equals(key.capability())
                || dependency.ir() != IR || dependency.runtime() != RUNTIME || !dependency.dependencies().isEmpty())
            || !body.dependencies().equals(closure.stream().map(Cells::digest).sorted().distinct().toList())) {
            throw new IllegalArgumentException("unbound learned artifact");
        }
    }

    public String pin() { return Cells.digest(body); }

    public static LearnedArtifact from(Learning.Trial trial, Candidate checked) {
        if (checked.fixtures() != 4
            || !trial.responseDigest().equals(Learning.digest(checked.response().getBytes(StandardCharsets.UTF_8)))) {
            throw new IllegalArgumentException("artifact response is outside the verified trial");
        }
        var attempt = trial.attempt();
        var key = new Lookup.Key(attempt.scope(), attempt.grant().actor(), attempt.grant().key());
        var dependencies = new TreeSet<String>();
        collect(checked.program(), dependencies);
        var closure = dependencies.stream()
            .map(name -> new Lookup.Body(key.capability(), IR, RUNTIME, name, List.of())).toList();
        var pins = closure.stream().map(Cells::digest).sorted().toList();
        var body = new Lookup.Body(key.capability(), IR, RUNTIME, checked.response(), pins);
        return new LearnedArtifact(key, attempt.run(), trial.activation().preparation().proof(), body, closure);
    }

    public boolean supports(Candidate checked) {
        if (!body.program().equals(checked.response())) return false;
        return supports(checked.program());
    }

    public boolean supports(List<Instruction> program) {
        var required = new TreeSet<String>();
        collect(program, required);
        return required.equals(new TreeSet<>(closure.stream().map(Lookup.Body::program).toList()));
    }

    private static void collect(List<Instruction> program, Set<String> dependencies) {
        for (var node : program) {
            switch (node) {
                case Operation operation -> dependencies.add("wheat " + operation.code());
                case Repeat repeat -> {
                    dependencies.add("quantity repeat");
                    collect(repeat.body(), dependencies);
                }
                case cc.research.generationrequest.Contract.TripRepeat repeat ->
                    throw new IllegalArgumentException("shared-trip trial cannot be admitted");
                case Guard guard -> {
                    dependencies.add("guard " + guard.condition().name());
                    collect(guard.body(), dependencies);
                }
            }
        }
    }

    /** A shortfall on a fresh, fully supplied request. The work identifies the
     * resolver result and exact body, but grants no right to execute it. */
    public record Defect(LearnedWork work, UUID checkedProof, long observed, long worldRevision,
                         int mature, int space, int carrying, int ceiling) {
        public Defect {
            Objects.requireNonNull(checkedProof);
            int demand = work.request().quantity();
            if (observed < work.observed() || observed >= work.workEnd() || worldRevision < 0
                || mature < demand || mature > work.request().grant().width() * work.request().grant().depth()
                || space < demand || carrying < 1 || ceiling < 0 || ceiling >= demand) {
                throw new IllegalArgumentException("unproven learned shortfall");
            }
        }

        public boolean binds(LearnedArtifact original) {
            return work.binds(original) && checkedProof.equals(original.checkedProof());
        }
    }

    public record Offer(Learning.Trial trial, String pin, long observed) {
        public Offer {
            Objects.requireNonNull(trial);
            if (pin == null || !pin.matches("[0-9a-f]{64}") || observed < trial.observed()
                || observed > trial.activation().cutoff()) {
                throw new IllegalArgumentException("learned artifact offer");
            }
        }

        public Lookup.Key key() {
            var attempt = trial.attempt();
            return new Lookup.Key(attempt.scope(), attempt.grant().actor(), attempt.grant().key());
        }
    }
}
