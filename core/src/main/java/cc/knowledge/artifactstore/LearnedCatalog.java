package cc.knowledge.artifactstore;

import cc.contract.LearnedArtifact;
import cc.contract.Lookup.Request;
import java.util.Optional;

/** The learned lookup profile adds a scoped revision and retains the configured profile. */
public interface LearnedCatalog extends Contract {
    Optional<LearnedArtifact> learned(Request request);
    long revision(Request request);
    int runtime(Request request);

    static long revision(Contract source, Request request) {
        return source instanceof LearnedCatalog learned ? learned.revision(request) : source.revision();
    }

    static int runtime(Contract source, Request request) {
        return source instanceof LearnedCatalog learned ? learned.runtime(request) : 1;
    }
}
