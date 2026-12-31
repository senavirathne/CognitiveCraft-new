package cc.knowledge;
import cc.contract.Types.*;
import cc.contract.Lookup;
import cc.contract.Cells;
import cc.knowledge.artifactstore.LearnedCatalog;
import java.util.List;
import java.util.Optional;

public final class Real extends cc.Composition.Immediate implements Knowledge.V2 {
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
