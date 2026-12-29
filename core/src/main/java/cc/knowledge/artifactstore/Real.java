package cc.knowledge.artifactstore;

import cc.contract.Lookup.*;
import cc.contract.Outcomes.Reason;
import cc.contract.Ports.Membership;
import cc.contract.Tasks;
import cc.contract.Types.Answer;
import java.nio.file.*;
import java.util.*;

/** Read side of the world catalog. No publisher exists in this version. Only an
 * unopened namespace is provably empty. Never import an unverified projection. */
public final class Real implements Contract {
    private final UUID world;
    private final Tasks.Directory grants;
    private final Membership roster;
    private final boolean empty;
    public Real(Path directory,UUID world,Tasks.Directory grants,Membership roster){
        this.world=world;this.grants=grants;this.roster=roster;
        empty=Files.notExists(directory.resolve("knowledge.v1"),LinkOption.NOFOLLOW_LINKS);
    }
    public boolean authorized(Request request){
        var read=request.authorized();
        var key=request.key();
        if(!world.equals(key.scope().world()) ||
           !grants.lookup(key.scope(),read.intent()).filter(read.grant()::equals).isPresent())return false;
        var rows=roster.citizens(key.scope());
        return rows.answer()==Answer.CITIZENS && rows.total()==1 &&
            rows.villagers().getFirst().equals(key.actor()) && roster.eligible(key.scope(),key.actor());
    }
    public long revision(){return 0;}
    public Page read(Request request){
        if(!authorized(request))return Page.failed(request.key(),revision(),Reason.AUTHORITY_DENIED);
        return empty ? new Page(request.key(),revision(),0,List.of(),Map.of(),Reason.NONE)
            : Page.failed(request.key(),revision(),Reason.STORAGE_UNAVAILABLE);
    }
}
