package cc.knowledge.artifactstore;

import cc.contract.LearnedArtifact;
import cc.contract.Learning;
import cc.contract.Lookup.Request;
import java.util.Optional;

/** The learned lookup profile adds a scoped revision and retains the configured profile. */
public interface LearnedCatalog extends Contract {
    /** Original history, the single linked intent and any successor share one published generation. */
    record State(LearnedArtifact original, Optional<LearnedArtifact.Defect> defect,
                 Optional<Learning.Repair> origin, Optional<java.util.UUID> consumed,
                 Optional<LearnedArtifact> successor) {
        public State(LearnedArtifact original, Optional<LearnedArtifact.Defect> defect) {
            this(original, defect, Optional.empty(), Optional.empty(), Optional.empty());
        }
        public State {
            java.util.Objects.requireNonNull(original);
            if (defect.isPresent() && (!defect.get().binds(original) || defect.get().work().catalogRevision() != 1)) {
                throw new IllegalArgumentException("unrelated learned disposition");
            }
            if (origin.isPresent()) {
                var link = origin.get();
                if (!link.admission().equals(original.firstTrial()) || !link.proof().equals(original.checkedProof())
                    || !link.pin().equals(original.pin()) || defect.isEmpty()
                    || !link.failure().equals(defect.get().work().request().run()))
                    throw new IllegalArgumentException("unrelated repair origin");
            }
            if (consumed.isPresent() && origin.isEmpty()) throw new IllegalArgumentException("missing repair origin");
            if (successor.isPresent()) {
                var next = successor.get();
                if (!next.key().equals(original.key()) || !consumed.filter(next.firstTrial()::equals).isPresent()
                    || original.pin().equals(next.pin()) || original.checkedProof().equals(next.checkedProof()))
                    throw new IllegalArgumentException("unrelated successor");
            }
        }

        public LearnedArtifact current() { return successor.orElse(original); }
        public boolean quarantined() { return defect.isPresent() && successor.isEmpty(); }
        public long revision() { return successor.isPresent() ? 3 : defect.isPresent() ? 2 : 1; }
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
