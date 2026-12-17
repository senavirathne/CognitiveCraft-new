package cc.research;
import cc.contract.Types.*;
public interface Research extends cc.contract.Continuation {
    Step<Assessment> evaluate(Context context, Resolution input);
}
