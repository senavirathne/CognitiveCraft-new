package cc.domain;
import cc.contract.Types.*;
import cc.contract.Ports.*;
import java.util.Optional;
import java.util.UUID;

public final class Real extends cc.Composition.Immediate implements Domain {
    /** A structured record inspection confers neither membership nor an actor. */
    public static final class RecordScope extends cc.Composition.Immediate {
        public RecordScope() { super(Component.Domain, Binding.SIMULATED); }

        public Step<Scoped> inspect(Context now, Intent input) {
            if (now.scope().mode() != Mode.SIMULATION || now.preview() || now.sequence() != 1
                    || input.form() != Form.COMMAND || input.purpose() != Action.REQUEST || input.simulated())
                throw new IllegalArgumentException("record scope");
            var dry = new Intent(input.form(), input.operation(), input.key(), input.arguments(), true);
            return answer(now, new Scoped(dry, now.scope().domain(), null, false, 0, true));
        }
    }

    private static final class CitizenPolicy {
        cc.Preview.Review scopeCitizen(Context now, Intent request) {
            String category = request.purpose() instanceof Naming ? "naming"
                : request.purpose() instanceof Enrollment ? "enrollment" : "identity";
            return new cc.Preview.Review(cc.Preview.Operation.POLICY, now, request, category);
        }
    }

    public static final class Inspection extends cc.Preview.Parent {
        private final CitizenPolicy policy;
        private final RecordScope records;
        public Inspection(Mode mode) {
            super(Component.Domain, mode);
            records = mode == Mode.SIMULATION ? new RecordScope() : null;
            policy = mode == Mode.SIMULATION ? new CitizenPolicy() : null;
        }
        protected Step<Scoped> inspect(Context now, Object input, Intent original) {
            return scope(now, (Intent) input, original);
        }
        private Step<Scoped> scope(Context now, Intent input, Intent original) {
            boolean addressed = input.operation().equals("address") || input.operation().equals("strategy");
            cc.Preview.require(!now.preview() && input.form() == Form.COMMAND
                && now.sequence() == (addressed ? 2 : 1) && input.simulated() == addressed);
            var request = addressed ? input : cc.Preview.dry(input);
            cc.Preview.require(original == null || original.equals(request));
            if ("history".equals(request.operation()) || "share".equals(request.operation()))
                return records.inspect(now, input);
            if ("identity".equals(request.operation())) {
                var category = policy.scopeCitizen(now, request).checked(cc.Preview.Operation.POLICY, now, request);
                cc.Preview.require(switch (category) {
                    case "enrollment" -> request.purpose() instanceof Enrollment;
                    case "naming" -> request.purpose() instanceof Naming;
                    case "identity" -> request.purpose() == Action.REQUEST || request.purpose() == Action.CITIZENS;
                    default -> false;
                });
            }
            return answer(now, new Scoped(request, now.scope().domain(), null, false, 0, true));
        }
    }

    private final cc.domain.sessionscope.Contract session=new cc.domain.sessionscope.Real();
    private final cc.domain.disclosure.Contract disclosure=new cc.domain.disclosure.Real();
    private final cc.domain.actorenrollment.Contract enrollment;
    private final Membership members;
    private final PrincipalSource source;
    public Real(PrincipalSource source,EntityAccess world,Membership members){
        super(Component.Domain,Binding.REAL);
        this.source=source;
        this.members=members;
        this.enrollment=new cc.domain.actorenrollment.Real(world,members);
    }
    public Step<Scoped> scope(Context context,Intent input){
        if(input.simulated() || !session.current(context,source))throw new IllegalArgumentException("session");
        var scope=context.scope();
        if(cc.contract.Tasks.request(input) && members instanceof cc.contract.Tasks.Directory directory)
            return answer(context,new cc.domain.bootstrapauthority.Real().authorize(context,source,input,members,directory));
        UUID actor=null;
        CommandReply reply=null;
        if(input.purpose() instanceof Enrollment target){
            reply=enrollment.select(scope,source,target);
            if(reply.answer()==Answer.ENROLLED)actor=target.villager();
        }else if(input.purpose()==Action.CITIZENS){
            reply=members.citizens(scope);
        }else if(!disclosure.metadata(input.purpose()))throw new IllegalArgumentException("unknown purpose");
        return answer(context,new Scoped(input,scope.domain(),actor,false,0,false,Optional.ofNullable(reply)));
    }
}
