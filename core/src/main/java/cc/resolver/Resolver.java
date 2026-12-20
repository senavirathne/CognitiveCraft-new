package cc.resolver;
import cc.contract.Types.*;
public interface Resolver {
    Step<Resolution> resolve(Context context, Inventory input);
}
