package cc.understanding;
import cc.contract.Types.*;
public interface Understanding extends cc.contract.Continuation<Intent> {
    Step<Intent> interpret(Context context, Envelope input);
}
