package cc.contract;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;

/** A fresh ordinary claim for one previously admitted artifact under current task bindings. */
public record LearnedWork(LearnedExecution.Window executionWindow, UUID lease, UUID proof, long observed,
                          String responseDigest, String pin, UUID admission, long catalogRevision)
        implements LearnedExecution {
    public LearnedWork {
        Objects.requireNonNull(executionWindow);
        Objects.requireNonNull(lease);
        Objects.requireNonNull(proof);
        Objects.requireNonNull(admission);
        var request = executionWindow.request();
        if (executionWindow.activation().isPresent()
            || executionWindow.cutoff() - executionWindow.entry() != Learning.ORDINARY_TICKS
            || observed < executionWindow.entry() || observed >= executionWindow.workEnd()
            || !responseDigest.matches("[a-f0-9]{64}") || !pin.matches("[a-f0-9]{64}") || catalogRevision < 1
            || lease.equals(request.run()) || lease.equals(request.trace()) || lease.equals(proof)
            || lease.equals(admission) || admission.equals(request.run()) || proof.equals(request.trace())) {
            throw new IllegalArgumentException("ordinary learned work claim");
        }
    }

    public Lookup.Key key() {
        return new Lookup.Key(request().scope(), request().grant().actor(), request().grant().key());
    }

    public boolean binds(LearnedArtifact artifact) {
        return key().equals(artifact.key()) && pin.equals(artifact.pin()) && admission.equals(artifact.firstTrial())
            && responseDigest.equals(Learning.digest(artifact.body().program().getBytes(StandardCharsets.UTF_8)));
    }
}
