package cc.coordination;
import cc.contract.Types.*;
public interface Coordination extends cc.contract.Continuation<Assignment> {
    Step<Assignment> assign(Context context, Resolution input);
}
