package cc.execution;

import cc.Preview;
import cc.contract.Types.*;
import cc.contract.Outcomes.Reason;
import static cc.Preview.Operation.ACTION;
import static cc.Preview.require;

public final class Real extends Preview.Parent {
    private static final class Runtime {
        Preview.Review perform(Context now, Assignment dry) {
            return new Preview.Review(ACTION, now, dry, now.preview() ? "teaching inspection" : "work inspection");
        }
    }
    private final Runtime runtime;
    public Real(Mode mode) {
        super(Component.Execution, mode);
        runtime = mode == Mode.SIMULATION ? new Runtime() : null;
    }
    protected Step<Progress> inspect(Context now, Object input, Intent original) {
        return execute(now, (Assignment) input, original);
    }
    private Step<Progress> execute(Context now, Assignment dry, Intent original) {
        require(original != null && dry.simulated() && dry.requiresCheck() && dry.actor() == null
            && dry.closure().isEmpty() && dry.remaining() == 0 && dry.allowance() == 0
            && dry.generation() == now.generation() && now.preview() == original.operation().equals("teach")
            && (now.preview() ? now.predecessor() : now.run()).equals(dry.job()));
        require(now.sequence() == switch (original.operation()) {
            case "work", "organize", "teach" -> 5;
            case "address", "plan" -> 6;
            case "strategy" -> 7;
            default -> throw new IllegalArgumentException("unsupported runtime");
        });
        String category = runtime.perform(now, dry).checked(ACTION, now, dry);
        require(category.equals(now.preview() ? "teaching inspection" : "work inspection"));
        return answer(now, new Progress(0, 0, Phase.ACTIVE, cc.platform.Lifecycle.NONE, 0, Reason.NONE, true));
    }
}
