package cc.execution;
import cc.contract.Types.*;
import cc.contract.Tasks;
import java.util.*;
public interface Execution extends cc.contract.Continuation<Progress> {
    Step<Progress> execute(Context context, Assignment input);

    /** No legacy implementation acquires dispatch authority by supplying an observation. */
    interface V2 extends Execution {
        Step<Receipt> executeEffect(Context context, EffectIntent authorized);
    }
    enum Kind { MOVE, HARVEST, PICKUP, TRANSFER }
    record EffectIntent(Tasks.Facts basis,UUID operation,UUID durableIntent,UUID claim,
                        UUID authorization,Kind kind,Tasks.Point position,int units,
                        Optional<UUID> custodyPredecessor) {
        public EffectIntent {
            Objects.requireNonNull(operation);Objects.requireNonNull(durableIntent);
            Objects.requireNonNull(claim);Objects.requireNonNull(authorization);
            Objects.requireNonNull(kind);Objects.requireNonNull(position);Objects.requireNonNull(custodyPredecessor);
            if(units<0 || units>basis.request().quantity() || (kind==Kind.MOVE)!=(units==0) ||
                (kind==Kind.TRANSFER || kind==Kind.PICKUP) && custodyPredecessor.isEmpty() ||
                kind==Kind.TRANSFER && !position.equals(basis.request().grant().target()))
                throw new IllegalArgumentException("invalid effect intent");
        }
    }
    /** Correlation evidence only. Durable attribution and duplicate checks precede any credit. */
    record Receipt(EffectIntent intent,UUID nativeEffect,UUID before,UUID after,long revision,int units) {
        public Receipt {
            Objects.requireNonNull(nativeEffect);Objects.requireNonNull(before);Objects.requireNonNull(after);
            if(before.equals(after) || revision<intent.basis().revision() || units<0 || units>intent.units()
                || (intent.kind()==Kind.MOVE)!=(units==0))
                throw new IllegalArgumentException("invalid effect evidence");
        }
    }
}
