package cc.research;

import cc.Preview;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import java.util.List;
import static cc.Preview.Operation.STUDY;
import static cc.Preview.require;

public final class Real extends Preview.Parent {
    private static final class Experiments {
        Preview.Review study(Context now, Resolution input) {
            return new Preview.Review(STUDY, now, input,
                input.inventory().scope().intent().operation().equals("teach") ? "method checks" : "plan checks");
        }
    }
    private final Experiments experiments;
    public Real(Mode mode) {
        super(Component.Research, mode);
        experiments = mode == Mode.SIMULATION ? new Experiments() : null;
    }
    protected Step<Assessment> inspect(Context now, Object input, Intent original) {
        return evaluate(now, (Resolution) input, original);
    }
    private Step<Assessment> evaluate(Context now, Resolution proposal, Intent original) {
        String op = Preview.check(now, proposal.inventory(), original).operation();
        require(now.preview() && List.of("teach", "plan", "strategy").contains(op)
            && now.sequence() == (op.equals("strategy") ? 5 : 4)
            && proposal.simulated() && proposal.pin().isEmpty() && proposal.revision() == 0
            && proposal.route() == Route.MISSING_IMPLEMENTATION && !proposal.inventory().complete()
            && "dry:selection".equals(proposal.inventory().support())
            && proposal.reasons().equals(List.of(Reason.KNOWLEDGE_REQUIRED)));
        var checks = experiments.study(now, proposal).checked(STUDY, now, proposal);
        require(checks.equals(op.equals("teach") ? "method checks" : "plan checks"));
        // Correlation only. No artifact or evidence of a trial is created.
        return answer(now, new Assessment(now.predecessor(), now.run(), 0, false, true));
    }
}
