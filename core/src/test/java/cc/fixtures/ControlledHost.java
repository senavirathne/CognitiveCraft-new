package cc.fixtures;

import java.util.*;
import java.util.concurrent.*;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import cc.contract.Ports.*;

public final class ControlledHost implements Player,Storage {
    public final UUID world=UUID.randomUUID();
    public final PrincipalSource a=person(), b=person();
    public PrincipalSource person(){return new PrincipalSource(world,UUID.randomUUID(),1,Host.DRIVER);}
    public final List<String> messages=new ArrayList<>();
    public final Map<UUID,Snapshot> disk=new LinkedHashMap<>();
    public boolean pause,fail;
    public CompletableFuture<Ack> pending;
    public Ack ack;
    public void reply(PrincipalSource who,String text){messages.add(who.principal()+" "+text);}
    public boolean receive(PrincipalSource who,Envelope input){throw new UnsupportedOperationException();}
    public List<UUID> suggest(PrincipalSource who,boolean only){return List.of();}
    public CompletionStage<ReadResult> read(Optional<Scope> s,long cursor,int limit) {
        return CompletableFuture.completedFuture(new ReadResult(disk.values().stream()
            .filter(r->s.isEmpty() || s.get().equals(r.scope())).skip(cursor).limit(limit).toList(),-1,Optional.empty()));
    }
    public CompletionStage<Ack> compareAndSet(Scope scope,Snapshot next,long expected){
        var id=next.status().run();
        var old=disk.get(id);
        boolean ok=!fail && (old==null?0:old.revision())==expected;
        if(ok)disk.put(id,next);
        ack=new Ack(id,scope,next.epoch(),next.generation(),next.revision(),ok);
        if(pause){pending=new CompletableFuture<>();return pending;}
        return CompletableFuture.completedFuture(ack);
    }
    public void close(){}
}
