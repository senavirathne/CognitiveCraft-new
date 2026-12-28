package cc.contract;
import java.util.*;
import cc.contract.Types.*;

public final class Outcomes {
    private Outcomes() {}
    public enum Shell { REAL_COMPLETE, PREVIEW_COMPLETE, UNAVAILABLE, REFUSED, CANCELLED, INTERRUPTED, FAILED, ANSWERED }
    public sealed interface Outcome permits Route, End, ResearchEnd {}
    public enum Route implements Outcome { RESOLVED, BLOCKED, UNSUPPORTED_RUNTIME, MISSING_IMPLEMENTATION,
                                            INCOMPATIBLE, UNAUTHORIZED, NEEDS_PLANNING }
    public enum End implements Outcome { SUCCEEDED, BLOCKED, FAILED, CANCELLED, INTERRUPTED }
    public enum ResearchEnd implements Outcome { ADMITTED, NOT_ADMITTED, BLOCKED, CANCELLED, INTERRUPTED }
    public enum Reason {
        NONE,REQUEST_INVALID,RESOURCE_MISSING,FACILITY_MISSING,KNOWLEDGE_REQUIRED,AUTHORITY_DENIED,
        UNSUPPORTED_PRIMITIVE,STALE_OBSERVATION,TARGET_UNAVAILABLE,TARGET_INVALID,DEPENDENCY_INCOMPATIBLE,
        ARTIFACT_INCOMPATIBLE,ARTIFACT_INVALID,ARTIFACT_QUARANTINED,BUDGET_EXHAUSTED,MODEL_UNAVAILABLE,
        STORAGE_LIMIT_REACHED,STORAGE_UNAVAILABLE,ACTOR_UNAVAILABLE,ACTION_TIMEOUT,ACTION_FAILED,
        CANCELLED,INTERRUPTED,UNSUPPORTED_RUNTIME
    }
    public enum Certainty { UNTOUCHED, PARTIAL, UNCERTAIN }
    public record Effects(Certainty certainty,int confirmed,int remaining,List<UUID> receipts) {
        public Effects { receipts=List.copyOf(receipts); }
    }
    public record Failure(Outcome outcome,Reason reason,Effects effects) {}
    public record Terminal(Shell shell,Optional<Outcome> last,Reason reason,Optional<Component> owner,
                           Binding binding,Effects effects) {}
}
