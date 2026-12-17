package cc.research;
import cc.contract.Types.*;
public interface Research extends cc.contract.Continuation<Assessment> {
    Step<Assessment> evaluate(Context context, Resolution input);
}
