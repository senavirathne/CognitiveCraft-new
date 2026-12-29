package cc.resolver;
import cc.contract.Types.*;
import cc.contract.Lookup;
public interface Resolver {
    Step<Resolution> resolve(Context context, Inventory input);
    interface V2 extends Resolver {
        Step<Lookup.Decision> resolve(Context context, Lookup.Input input);
    }
}
