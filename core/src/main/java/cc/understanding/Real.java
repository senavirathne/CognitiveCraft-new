package cc.understanding;

import cc.Preview;
import cc.contract.Types.*;
import static cc.Preview.Operation.LANGUAGE;
import static cc.Preview.require;

/** The parser supplies the original structured intent. Text alone can only ask for clarification. */
public final class Real extends Preview.Parent {
    private static final class LanguageService {
        Preview.Review propose(Context now, Envelope text) {
            return new Preview.Review(LANGUAGE, now, text, "clarification");
        }
    }
    private final LanguageService language;
    public Real(Mode mode) {
        super(Component.Understanding, mode);
        language = mode == Mode.SIMULATION ? new LanguageService() : null;
    }
    protected Step<Intent> inspect(Context now, Object input, Intent original) {
        return interpret(now, (Envelope) input, original);
    }
    private Step<Intent> interpret(Context now, Envelope text, Intent original) {
        require(!now.preview() && now.sequence() == 1 && !text.payload().isBlank());
        if (original != null) {
            require(text.form() == Form.COMMAND && original.form() == text.form()
                && ("address".equals(original.operation()) || "strategy".equals(original.operation())));
            return answer(now, original);
        }
        var reply = language.propose(now, text);
        require("clarification".equals(reply.checked(LANGUAGE, now, text)));
        // Terminal clarification, without a proposed operation, target or retained text.
        return answer(now, new Intent(text.form(), "", "", java.util.Map.of(), true));
    }
}
