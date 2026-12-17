package cc.knowledge;
import cc.contract.Types.*;
public interface Knowledge extends cc.contract.Continuation<Inventory> {
    Step<Inventory> lookup(Context context, Scoped input);
    Step<Publication> publish(Context context, Assessment assessment);
}
