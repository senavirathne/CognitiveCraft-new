package cc.coordination;

import cc.Preview;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import java.util.List;
import static cc.Preview.Operation.PLAN;
import static cc.Preview.require;

public final class Real extends Preview.Parent {
    private static final class JobService {
        Preview.Review coordinate(Context now, Resolution input) {
            return new Preview.Review(PLAN, now, input,
                input.inventory().scope().intent().operation().equals("plan") ? "work plan" : "strategy review");
        }
    }
    private final JobService jobs;
    public Real(Mode mode) {
        super(Component.Coordination, mode);
        jobs = mode == Mode.SIMULATION ? new JobService() : null;
    }
    protected Step<Assignment> inspect(Context now, Object input, Intent original) {
        return assign(now, (Resolution) input, original);
    }
    private Step<Assignment> assign(Context now, Resolution proposal, Intent original) {
        var view = proposal.inventory();
        String op = Preview.check(now, view, original).operation();
        require(proposal.simulated() && proposal.pin().isEmpty() && proposal.reasons().isEmpty()
            && proposal.revision() == 0 && (now.preview()
                ? proposal.route() == Route.RESOLVED && !view.complete()
                : proposal.route() == Route.NEEDS_PLANNING && view.complete()));
        switch (op) {
            case "history", "share" -> require(now.preview() && now.sequence() == 3 &&
                view.support().equals(op.equals("history") ? "history:lookup" : "share:publish"));
            case "plan", "strategy" -> {
                require(now.preview() && now.sequence() == (op.equals("plan") ? 5 : 6)
                    && "dry:selection".equals(view.support()));
                var plan = jobs.coordinate(now, proposal).checked(PLAN, now, proposal);
                require(plan.equals(op.equals("plan") ? "work plan" : "strategy review"));
            }
            case "address", "organize", "work" -> require(!now.preview() &&
                now.sequence() == (op.equals("address") ? 5 : 4) && "dry:selection".equals(view.support()));
            default -> throw new IllegalArgumentException("unsupported assignment");
        }
        return answer(now, new Assignment(now.run(), null, List.of(), 0, now.generation(), 0, true, true));
    }
}
