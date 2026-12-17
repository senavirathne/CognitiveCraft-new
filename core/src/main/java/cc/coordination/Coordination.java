package cc.coordination;
import cc.contract.Types.*;
public interface Coordination extends cc.contract.Continuation {
    Step<Assignment> assign(Context context, Resolution input);
}
