package cc.knowledge;
import cc.contract.Types.*;
import cc.contract.Lookup;
public interface Knowledge extends cc.contract.Continuation<Inventory> {
    Step<Inventory> lookup(Context context, Scoped input);
    Step<Publication> publish(Context context, Assessment assessment);
    interface V2 extends Knowledge {
        Step<Lookup.View> lookup(Context context, Lookup.Request request);
    }
}
