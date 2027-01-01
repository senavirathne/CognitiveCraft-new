package cc.knowledge;
import cc.contract.Types.*;
import cc.contract.Lookup;
import cc.contract.Cells;
import cc.knowledge.artifactstore.LearnedCatalog;
import java.util.List;
import java.util.Optional;

public final class Real extends cc.Composition.Immediate implements Knowledge.V2 {
    public enum Method { LOOKUP, PUBLISH }
    public record Review(String child, Method method, Context context, Scoped subject) {}

    /** The deferred repository only describes a dry operation. It has no store or writer. */
    private static final class Repository {
        Review lookup(Context now, Scoped subject) {
            return new Review("1.3.3", Method.LOOKUP, now, subject);
        }
        Review publish(Context now, Scoped subject) {
            return new Review("1.3.3", Method.PUBLISH, now, subject);
        }
    }

    public static final class RecordReview extends cc.Preview.Parent {
        private final Repository repository;

        public RecordReview(Mode mode) {
            super(Component.Knowledge, mode);
            repository = mode == Mode.SIMULATION ? new Repository() : null;
        }

        protected Step<Inventory> inspect(Context now, Object input, Intent original) {
            var subject = (Scoped) input;
            var intent = cc.Preview.check(now, subject, original);
            if (supports(intent)) return lookup(now, subject);
            String op = intent.operation();
            boolean addressed = op.equals("address") || op.equals("strategy");
            cc.Preview.require(!now.preview() && now.sequence() == (addressed ? 3 : 2));
            boolean selection = switch (op) {
                case "work", "organize", "teach", "plan", "address", "strategy" -> true;
                case "catalog" -> false;
                default -> throw new IllegalArgumentException("unsupported inspection");
            };
            // Completeness here covers only the submitted dry candidate set.
            // Record views and metadata never establish a supported miss.
            String category = selection ? "dry:selection" : intent.purpose() == Action.INFERENCE
                ? "metadata:inference" : "metadata:catalog";
            return answer(now, new Inventory(subject, selection, category, List.of(), false, false, true));
        }

        public static boolean supports(Intent intent) {
            return intent.purpose() == Action.REQUEST
                && ("history".equals(intent.operation()) || "share".equals(intent.operation()));
        }

        private static void check(Context now, Scoped input) {
            if (now.scope().mode() != Mode.SIMULATION || now.preview() || now.sequence() != 2
                    || now.predecessor() == null || !now.scope().domain().equals(input.domain())
                    || input.actor() != null || input.permitted() || input.reply().isPresent() || input.revision() != 0
                    || !input.simulated() || !input.intent().simulated() || !supports(input.intent()))
                throw new IllegalArgumentException("record inspection");
        }

        public Step<Inventory> lookup(Context now, Scoped subject) {
            if (repository == null) return answer(now, null);
            check(now, subject);
            Review reply = "history".equals(subject.intent().operation())
                ? repository.lookup(now, subject) : repository.publish(now, subject);
            return answer(now, accept(now, subject, reply));
        }

        public static Inventory accept(Context now, Scoped input, Review reply) {
            check(now, input);
            boolean history = "history".equals(input.intent().operation());
            if (!"1.3.3".equals(reply.child()) || !now.equals(reply.context()) || !input.equals(reply.subject())
                    || reply.method() != (history ? Method.LOOKUP : Method.PUBLISH))
                throw new IllegalStateException("wrong repository review");
            return new Inventory(input, false, history ? "history:lookup" : "share:publish",
                List.of(), false, false, true);
        }
    }

    private final cc.knowledge.publicsurface.Contract surface=new cc.knowledge.publicsurface.Real();
    private final cc.knowledge.artifactstore.Contract source;
    public Real(){this(null);}
    public Real(cc.knowledge.artifactstore.Contract source){
        super(Component.Knowledge,Binding.REAL);this.source=source;
    }
    public Step<Lookup.View> lookup(Context context,Lookup.Request request){
        if(source==null || !Lookup.sameRun(context,request.authorized().context(),2,request.domain().output()))
            throw new IllegalArgumentException("task lookup scope");
        var page=new cc.knowledge.exactlookup.Real().lookup(request,source);
        long revision=page.fault()==cc.contract.Outcomes.Reason.AUTHORITY_DENIED?page.revision():LearnedCatalog.revision(source,request);
        return answer(context,new cc.knowledge.inventoryfence.Real().inspect(context,request,page,revision,
            LearnedCatalog.runtime(source,request)));
    }
    public Step<Inventory> lookup(Context context,Scoped input){
        cc.Composition.requireReal(input);
        if(context.preview() || context.scope().mode()!=Mode.PRODUCTION ||
                !context.scope().domain().equals(input.domain()) || input.permitted() ||
                input.actor()!=null || input.reply().isPresent())throw new IllegalArgumentException("metadata scope");
        var reply=surface.read(input.intent().purpose());
        return answer(context,new Inventory(input,false,"public",List.of(),false,false,false,Optional.of(reply)));
    }
    /** Prepare the typed settlement. Only the file worker can commit or expose its decision. */
    public CommandReply publish(Context now,Cells.Plan plan,Cells.Result result){
        var request=plan.request();
        if(!source.authorized(request) || result.expected()!=source.revision() || result.expected()!=plan.expected()
            || !result.run().equals(now.run()) || !result.key().equals(request.key()) || now.preview()
            || !result.decision().equals(plan.decision()) || !result.program().equals(plan.program())
            || (plan.program().selectsSource()
                ? !Cells.inside(request.authorized().grant(),result.point())
                    || !request.authorized().grant().crop().equals(result.observed().block())
                : !result.point().equals(request.authorized().grant().target())) || now.tick()!=result.tick()
            || !result.dimension().equals(request.authorized().grant().dimension())
            || !Lookup.sameRun(now,request.authorized().context(),5,now.predecessor()))
            return new CommandReply(Answer.CELL_REFUSED);
        return new CommandReply(result);
    }
    public Step<Publication> publish(Context context,Assessment input){
        throw new UnsupportedOperationException("read-only surface");
    }
}
