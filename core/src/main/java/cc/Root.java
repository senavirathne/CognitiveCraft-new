package cc;

import java.util.*;
import java.util.concurrent.*;
import java.nio.charset.StandardCharsets;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import cc.contract.Ports.*;
import cc.platform.Lifecycle;
import cc.platform.Recorder;
import cc.platform.Scheduler;
import static cc.contract.Types.Component.*;
import static cc.platform.Context.match;
import static cc.platform.Context.scope;
import static cc.platform.Lifecycle.*;

final class Root implements App {
    private record Request(List<Component> route,Object input){}
    private record Closed(Scope scope,Status status){}
    private final UUID world;
    private final Host host;
    private final Mode mode;
    private final int delay;
    private final Player player;
    private final Storage store;
    private final Composition.Graph graph;
    private final Recorder recorder=new Recorder(false);
    private final Map<UUID,PrincipalSource> connected=new HashMap<>();
    private final Map<UUID,Closed> history=new LinkedHashMap<>();
    private final Scheduler<Run> scheduler=new Scheduler<>();
    private final Thread thread=Thread.currentThread();
    private final Queue<Snapshot> recovery=new ArrayDeque<>();
    private CompletableFuture<ReadResult> pages;
    private CompletableFuture<Ack> recovering;
    private long tick;
    private boolean available,stopped,broken;

    Root(UUID world,Host host,Mode mode,int delay,Player player,Storage store,Composition.Graph graph){
        this.world=Objects.requireNonNull(world);
        this.host=Objects.requireNonNull(host);
        this.mode=mode;this.delay=delay;this.player=player;this.store=store;this.graph=graph;
        pages=store.read(Optional.empty(),0,64).toCompletableFuture();
    }
    private void confined(){
        if(Thread.currentThread()!=thread||stopped)throw new IllegalStateException();
    }
    private void remember(Scope scope,Status status){
        history.put(status.run(),new Closed(scope,status));
        if(history.size()>64)history.remove(history.keySet().iterator().next());
    }
    private void recover(){
        if(broken)return;
        try{
            if(pages!=null){
                if(!pages.isDone())return;
                var batch=pages.join();
                if(batch.failure().isPresent())throw new IllegalStateException();
                for(var row:batch.rows()){
                    if(!world.equals(row.scope().world())||mode!=row.scope().mode())continue;
                    if(row.status().terminal().isPresent())remember(row.scope(),row.status());
                    else {
                        var old=row.status();
                        var terminal=end(Shell.INTERRUPTED,Reason.INTERRUPTED,old.stages());
                        var updated=transition(old.run(),old.trace(),Phase.CLOSED,old.stages(),0,terminal);
                        recovery.add(new Snapshot(row.scope(),row.epoch()+1,row.generation()+1,row.revision()+1,updated));
                    }
                }
                pages=batch.cursor()<0?null:store.read(Optional.empty(),batch.cursor(),64).toCompletableFuture();
                if(pages!=null)return;
            }
            if(recovering!=null){
                if(!recovering.isDone())return;
                var row=recovery.remove();
                var ack=recovering.join();
                if(!match(row,ack)||!ack.committed())throw new IllegalStateException();
                remember(row.scope(),row.status());
                recovering=null;
            }
            if(recovery.isEmpty())available=true;
            else{
                var row=recovery.element();
                recovering=store.compareAndSet(row.scope(),row,row.revision()-1).toCompletableFuture();
            }
        }catch(RuntimeException e){broken=true;}
    }
    public boolean ready(){return available&&!stopped&&!broken;}
    public void tick(){
        confined();tick++;
        if(!available){recover();return;}
        scheduler.slice(Run::advance);
    }
    public void close(){confined();stopped=true;connected.clear();store.close();}
    public void connect(PrincipalSource who){
        confined();
        if(who.host()!=host||!world.equals(who.world())||who.principal()==null||who.epoch()<0)
            throw new IllegalArgumentException();
        var current=connected.get(who.principal());
        if(current==null||current.epoch()<who.epoch())connected.put(who.principal(),who);
    }
    public void disconnect(PrincipalSource who){confined();connected.remove(who.principal(),who);}
    private boolean valid(PrincipalSource who){return who!=null&&who.equals(connected.get(who.principal()));}
    private void reply(PrincipalSource who,String text){if(valid(who))player.reply(who,text);}
    private static void require(boolean ok){if(!ok)throw new IllegalArgumentException();}
    private static int bytes(String s){
        require(s!=null&&s.length()<=2048&&StandardCharsets.UTF_8.newEncoder().canEncode(s));
        return s.getBytes(StandardCharsets.UTF_8).length;
    }
    private static UUID id(String raw){
        var id=UUID.fromString(raw);require(id.toString().equals(raw));return id;
    }
    private static Request parse(Envelope envelope){
        String raw=envelope.payload();
        require(bytes(raw)<=2048 && raw.chars().noneMatch(Character::isISOControl));
        if(envelope.form()==Form.CHAT||raw.startsWith("ask ")){
            require(envelope.form()!=Form.CHAT||raw.startsWith("@cc "));
            String text=raw.substring(4);
            require(!text.isBlank()&&bytes(text)<=512);
            return new Request(List.of(Understanding),new Envelope(envelope.form(),text));
        }
        String[] parts=raw.split(" ",-1);
        String operation,key="generic";
        Map<String,String> args=new HashMap<>();
        switch(parts[0]){
            case "request" -> {
                require(parts.length>=3&&parts.length<=19);
                operation=parts[1];key=parts[2];
                require(key.matches("[a-z0-9_.:/-]{1,96}"));
                for(int i=3;i<parts.length;i++){
                    String[] pair=parts[i].split("=",2);
                    require(pair.length==2&&pair[0].matches("[a-z][a-z0-9_]{0,31}"));
                    require(!Set.of("owner","world","scope","domain","epoch","role","identity","principal","player",
                        "grant","authority","actor","permission","permit","mode","run","token","generation").contains(pair[0]));
                    require(!pair[1].isBlank()&&bytes(pair[1])<=128&&pair[1].chars().noneMatch(Character::isWhitespace));
                    require(args.putIfAbsent(pair[0],pair[1])==null);
                }
            }
            case "name" -> {
                require(parts.length>=3);id(parts[1]);
                String label=raw.substring(42);
                require(label.matches("\"[^\"]{1,48}\""));operation="identity";
            }
            case "enroll" -> {require(parts.length==2);id(parts[1]);operation="identity";}
            case "citizens" -> {require(parts.length==1);operation="identity";}
            case "catalog","inference" -> {require(parts.length==1);operation="catalog";}
            default -> throw new IllegalArgumentException();
        }
        var route=switch(operation){
            case "work","organize" -> List.of(Domain,Knowledge,Resolver,Coordination,Execution);
            case "teach" -> List.of(Domain,Knowledge,Resolver,Research,Execution);
            case "address" -> List.of(Understanding,Domain,Knowledge,Resolver,Coordination,Execution);
            case "identity" -> List.of(Domain);
            case "catalog" -> List.of(Domain,Knowledge);
            case "plan" -> List.of(Domain,Knowledge,Resolver,Research,Coordination,Execution);
            case "history","share" -> List.of(Domain,Knowledge,Coordination);
            case "strategy" -> List.of(Understanding,Domain,Knowledge,Resolver,Research,Coordination,Execution);
            default -> throw new IllegalArgumentException();
        };
        return new Request(route,route.getFirst()==Understanding?envelope:new Intent(Form.COMMAND,operation,key,args,false));
    }
    private CompletionStage<Submission> reject(PrincipalSource source,Reason why){
        reply(source,"request rejected: "+why);
        return CompletableFuture.completedFuture(new Rejected(why));
    }
    public CompletionStage<Submission> submit(PrincipalSource source,Envelope input){
        confined();
        if(!valid(source))return reject(source,Reason.AUTHORITY_DENIED);
        if(!ready())return reject(source,Reason.STORAGE_UNAVAILABLE);
        Request request;
        try{request=parse(input);}catch(IllegalArgumentException|IndexOutOfBoundsException ex){return reject(source,Reason.REQUEST_INVALID);}
        Run run=new Run(source,request);
        if(!scheduler.admit(source.principal(),run))return reject(source,Reason.BUDGET_EXHAUSTED);
        run.write(transition(run.id,run.trace,Phase.ACTIVE,List.of(),400,null),0);
        return run.submission;
    }
    public boolean receive(PrincipalSource who,Envelope input){
        confined();
        String raw=input.payload();
        if(input.form()==Form.CHAT&&!raw.startsWith("@cc "))return false;
        if(input.form()==Form.COMMAND&&(raw.startsWith("status ")||raw.startsWith("cancel "))){
            try{
                var key=id(raw.substring(7));
                reply(who,(raw.startsWith("cancel ")?cancel(who,key):status(who,key)).message());
            }catch(IllegalArgumentException ex){reply(who,"run unavailable");}
        }else submit(who,input);
        return true;
    }
    public Status status(PrincipalSource who,UUID key){
        confined();
        if(valid(who)){
            var run=scheduler.find(who.principal());
            if(run!=null&&run.accepted&&run.id.equals(key))return run.current();
            var stored=history.get(key);
            if(stored!=null&&stored.scope().equals(scope(who,mode)))return stored.status();
        }
        return new Status(null,null,Phase.FENCED,List.of(),0,Optional.empty(),"run unavailable");
    }
    public Status cancel(PrincipalSource who,UUID key){
        confined();
        if(valid(who)){
            var run=scheduler.find(who.principal());
            if(run!=null&&run.id.equals(key)&&run.phase==Phase.ACTIVE){
                run.generation++;
                run.finish(Shell.CANCELLED,Reason.CANCELLED);
            }
        }
        return status(who,key);
    }
    public List<UUID> suggest(PrincipalSource who,boolean cancellable){
        confined();
        if(!valid(who))return List.of();
        List<UUID> ids=new ArrayList<>();
        var run=scheduler.find(who.principal());
        if(run!=null&&run.accepted&&(!cancellable||run.phase==Phase.ACTIVE))ids.add(run.id);
        if(!cancellable)for(var item:history.values()){
            if(ids.size()==16)break;
            if(item.scope().equals(scope(who,mode)))ids.add(item.status().run());
        }
        return List.copyOf(ids);
    }

    private final class Run {
        final PrincipalSource source;
        final Scope scope;
        final UUID id=UUID.randomUUID(),trace=UUID.randomUUID();
        final long start=tick,deadline=tick+400;
        final List<Component> route;
        final List<Stage> stages=new ArrayList<>();
        final CompletableFuture<Submission> submission=new CompletableFuture<>();
        Phase phase=Phase.PENDING;
        long generation=1,due,publication;
        boolean accepted;
        Object value;
        Snapshot expected;
        CompletableFuture<Ack> ack;
        CompletableFuture<ReadResult> reread;
        Run(PrincipalSource source,Request request){
            this.source=source;scope=scope(source,mode);
            route=request.route();value=request.input();
        }
        Status current(){return transition(id,trace,phase,stages,deadline-tick,null);}
        void write(Status status,long revision){
            expected=new Snapshot(scope,source.epoch(),generation,revision+1,status);
            publication=Math.min(tick+100,deadline);
            ack=store.compareAndSet(scope,expected,revision).toCompletableFuture();
        }
        void finish(Shell shell,Reason reason){
            phase=Phase.CLOSING;value=null;
            write(transition(id,trace,Phase.CLOSED,stages,deadline-tick,end(shell,reason,stages)),1);
        }
        void publish(Status status){
            phase=Phase.CLOSED;
            remember(scope,status);
            scheduler.release(source.principal(),this);
            reply(source,status.message());
        }
        void fail(){
            if(!accepted){
                submission.complete(new Rejected(Reason.STORAGE_UNAVAILABLE));
                scheduler.release(source.principal(),this);
                reply(source,"request rejected: storage unavailable");
            }else{
                phase=Phase.FENCED;
                reply(source,current().message());
            }
        }
        void reconcile(long cursor){
            phase=Phase.RECONCILING;
            reread=store.read(Optional.of(scope),cursor,64).toCompletableFuture();
        }
        void advance(){
            if(phase==Phase.FENCED)return;
            try{
                if(phase==Phase.RECONCILING){
                    if(tick>=deadline){fail();return;}
                    if(!reread.isDone())return;
                    var batch=reread.join();
                    if(batch.failure().isPresent()){fail();return;}
                    for(var snap:batch.rows()){
                        if(snap.scope().equals(scope)&&snap.status().run().equals(id)&&snap.status().terminal().isPresent()){
                            publish(snap.status());return;
                        }
                    }
                    if(batch.cursor()>=0)reconcile(batch.cursor());else fail();
                    return;
                }
                if(phase==Phase.PENDING||phase==Phase.CLOSING){
                    if(tick>publication||ack.isCompletedExceptionally()){
                        if(accepted)reconcile(0);else fail();
                        return;
                    }
                    if(!ack.isDone())return;
                    var answer=ack.join();
                    if(!match(expected,answer))return;
                    if(!answer.committed()){fail();return;}
                    if(phase==Phase.CLOSING){publish(expected.status());return;}
                    phase=Phase.ACTIVE;accepted=true;due=tick+delay;
                    submission.complete(new Accepted(id));
                    reply(source,"accepted run "+id);
                    return;
                }
                if(tick>=deadline-120){finish(Shell.FAILED,Reason.BUDGET_EXHAUSTED);return;}
                if(tick<due)return;
                int i=stages.size();
                var owner=route.get(i);
                var previous=i==0?null:route.get(i-1);
                boolean preview=owner==Research&&previous==Resolver ||
                    previous==Research&&(owner==Execution||owner==Coordination) ||
                    previous==Knowledge&&owner==Coordination;
                UUID link=i==0?trace:stages.getLast().output();
                Context context=new Context(scope,source.epoch(),id,generation,deadline,
                    new Budget(start,deadline,120),i+1,link,tick,preview);
                Step<?> step=graph.invoke(owner,context,value);
                var s=step.stage();
                if(!s.predecessor().equals(link)||s.sequence()!=i+1||s.owner()!=owner||s.previewOnly()!=preview)
                    throw new IllegalStateException();
                stages.add(s);
                recorder.record(s,tick);
                if(step instanceof Halt<?> halt){
                    finish(Shell.UNAVAILABLE,halt.failure().reason());
                }else if(step instanceof Ready<?> ready&&mode==Mode.SIMULATION&&ready.value() instanceof Value sample&&sample.simulated()){
                    value=sample;due=tick+delay;
                    if(stages.size()==route.size())finish(Shell.PREVIEW_COMPLETE,Reason.NONE);
                }else finish(Shell.FAILED,Reason.ARTIFACT_INVALID);
            }catch(RuntimeException ex){
                if(phase==Phase.ACTIVE)finish(Shell.FAILED,Reason.ACTION_FAILED);
                else fail();
            }
        }
    }
}
