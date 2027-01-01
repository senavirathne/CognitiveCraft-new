package cc.knowledge.artifactstore;

import cc.contract.LearnedArtifact;
import cc.contract.Lookup.Request;
import java.util.Optional;

/** The learned lookup profile adds a scoped revision and retains the configured profile. */
public interface LearnedCatalog extends Contract {
    /** Both values come from one published generation. */
    record State(LearnedArtifact original, Optional<LearnedArtifact.Defect> defect) {
        public State {
            java.util.Objects.requireNonNull(original);
            if (defect.isPresent() && (!defect.get().binds(original) || defect.get().work().catalogRevision() != 1)) {
                throw new IllegalArgumentException("unrelated learned disposition");
            }
        }

        public long revision() { return defect.isPresent() ? 2 : 1; }
    }

    Optional<LearnedArtifact> learned(Request request);
    default Optional<LearnedArtifact.Defect> defect(Request request) { return Optional.empty(); }
    long revision(Request request);
    int runtime(Request request);

    static long revision(Contract source, Request request) {
        return source instanceof LearnedCatalog learned ? learned.revision(request) : source.revision();
    }

    static int runtime(Contract source, Request request) {
        return source instanceof LearnedCatalog learned ? learned.runtime(request) : 1;
    }
}
