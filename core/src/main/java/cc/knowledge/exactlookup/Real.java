package cc.knowledge.exactlookup;
import cc.contract.Lookup.*;
import cc.knowledge.artifactstore.LearnedCatalog;
import cc.contract.Outcomes.Reason;
public final class Real implements Contract {
    public Page lookup(Request request,cc.knowledge.artifactstore.Contract source){
        if(!source.authorized(request))return Page.failed(request.key(),0,Reason.AUTHORITY_DENIED);
        long start=LearnedCatalog.revision(source,request);
        var page=source.read(request);
        if(!request.key().equals(page.key()))return Page.failed(request.key(),start,Reason.AUTHORITY_DENIED);
        if(page.revision()!=start || LearnedCatalog.revision(source,request)!=start)
            return Page.failed(request.key(),start,Reason.STALE_OBSERVATION);
        return page;
    }
}
