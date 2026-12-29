package cc.knowledge.exactlookup;
import cc.contract.Lookup.*;
import cc.contract.Outcomes.Reason;
public final class Real implements Contract {
    public Page lookup(Request request,cc.knowledge.artifactstore.Contract source){
        if(!source.authorized(request))return Page.failed(request.key(),0,Reason.AUTHORITY_DENIED);
        long start=source.revision();
        var page=source.read(request);
        if(!request.key().equals(page.key()))return Page.failed(request.key(),start,Reason.AUTHORITY_DENIED);
        if(page.revision()!=start || source.revision()!=start)
            return Page.failed(request.key(),start,Reason.STALE_OBSERVATION);
        return page;
    }
}
