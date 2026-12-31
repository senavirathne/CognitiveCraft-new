package cc.knowledge.artifactstore;

import cc.contract.Lookup.*;
import cc.contract.Outcomes.Reason;
import cc.contract.Ports.Membership;
import cc.contract.Tasks;
import cc.contract.Cells;
import cc.contract.LearnedArtifact;
import cc.contract.Types.Answer;
import java.nio.file.*;
import java.util.*;

/** Only the checked generation published by the storage worker can supply methods. */
public final class Real implements LearnedCatalog {
    private final UUID world;
    private final Tasks.Directory grants;
    private final Membership roster;
    private final boolean empty;
    private final java.util.function.Supplier<Cells.Index> current;
    private final java.util.function.Predicate<Tasks.Grant> learns;
    private final java.util.function.Supplier<Map<Key,LearnedArtifact>> learned;
    public Real(Path directory,UUID world,Tasks.Directory grants,Membership roster){
        this(directory,world,grants,roster,()->new Cells.Index(0,Map.of()));
    }
    public Real(Path directory,UUID world,Tasks.Directory grants,Membership roster,
                java.util.function.Supplier<Cells.Index> current){
        this(directory,world,grants,roster,current,ignored->false,Map::of);
    }
    public Real(Path directory,UUID world,Tasks.Directory grants,Membership roster,
                java.util.function.Supplier<Cells.Index> current,
                java.util.function.Predicate<Tasks.Grant> learns,
                java.util.function.Supplier<Map<Key,LearnedArtifact>> learned){
        this.current=current;
        this.learns=learns;
        this.learned=learned;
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
    public long revision(){return current.get().revision();}
    public long revision(Request request){
        if(!learns.test(request.authorized().grant()))return revision();
        return learned.get().containsKey(request.key()) ? 1 : 0;
    }
    public int runtime(Request request){
        return learns.test(request.authorized().grant()) ? LearnedArtifact.RUNTIME : 1;
    }
    public Optional<LearnedArtifact> learned(Request request){
        if(!empty || !learns.test(request.authorized().grant()) || !authorized(request))return Optional.empty();
        return Optional.ofNullable(learned.get().get(request.key()));
    }
    private Page learnedPage(Request request){
        var key=request.key();
        var method=learned.get().get(key);
        long revision=method==null?0:1;
        if(!empty)return Page.failed(key,revision,Reason.STORAGE_UNAVAILABLE);
        if(method==null)return new Page(key,0,0,List.of(),Map.of(),Reason.NONE);
        var entries=new HashMap<String,Entry>();
        for(var body:method.closure()){
            var pin=Cells.digest(body);
            entries.put(pin,new Entry(pin,body,method.firstTrial(),revision,false,true,true,true));
        }
        var root=new Entry(method.pin(),method.body(),method.firstTrial(),revision,false,true,true,true);
        entries.put(root.hash(),root);
        return new Page(key,revision,1,List.of(root),entries,Reason.NONE);
    }
    public Optional<Cells.Result> method(Request request){
        if(!empty || !authorized(request))return Optional.empty();
        return Optional.ofNullable(current.get().methods().get(request.key()));
    }
    public Page read(Request request){
        if(!authorized(request))return Page.failed(request.key(),revision(),Reason.AUTHORITY_DENIED);
        if(learns.test(request.authorized().grant()))return learnedPage(request);
        var index=current.get();
        if(!empty)return Page.failed(request.key(),index.revision(),Reason.STORAGE_UNAVAILABLE);
        var result=index.methods().get(request.key());
        if(result==null)return new Page(request.key(),index.revision(),0,List.of(),Map.of(),Reason.NONE);
        var entries=new HashMap<String,Entry>();
        for(var body:result.program().bodies()){
            var pin=Cells.digest(body);
            entries.put(pin,new Entry(pin,body,result.decision(),result.expected()+1,false,true,true,true));
        }
        return new Page(request.key(),index.revision(),1,List.of(entries.get(result.program().pin())),entries,Reason.NONE);
    }
}
