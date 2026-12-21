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
    private record Request(List<Component> route,Object input,String operation){}
    private record Entry(Scope scope,Status status){}
    private final UUID world;
    private final Host host;
    private final Mode mode;
    private final int delay;
    private final Player player;
    private final Storage store;
    private final Composition.Graph graph;
    private final Clock clock;
    // Runs before each clock read: steps an in-process clock. A server steps its own.
    private final Runnable hostTick;
    private final long origin;
    private final Recorder recorder;
    private final Map<UUID,PrincipalSource> connected=new HashMap<>();
    private static final int HOT_LIMIT=64;
    // Closed and fenced runs, oldest first.
    private final SequencedMap<UUID,Entry> history=new LinkedHashMap<>();
    private final Scheduler<Run> scheduler=new Scheduler<>();
    private final Thread thread=Thread.currentThread();
    private final Queue<Snapshot> recovery=new ArrayDeque<>();
    // Each retry owns a non-evictable fence in history, so there are at most HOT_LIMIT.
    private final List<Run> unresolved=new ArrayList<>(HOT_LIMIT);
    private CompletableFuture<ReadResult> pages;
    private CompletableFuture<Ack> recovering;
    // tick counts the bound clock from its reading at bind.
    private long tick,recoveryRevision=-1;
    private static final long RECOVERY_LIMIT=400,READ_RETRY=20;
    private boolean available,stopped,broken;

    Root(UUID world,Host host,Mode mode,int delay,Player player,Storage store,Clock clock,Runnable hostTick,
         Composition.Graph graph,Recorder recorder){
        this.recorder=recorder;
        this.world=Objects.requireNonNull(world);
        this.host=Objects.requireNonNull(host);
        Objects.requireNonNull(mode);
        Objects.requireNonNull(player);
        Objects.requireNonNull(store);
        this.mode=mode;this.delay=delay;this.player=player;this.store=store;this.graph=graph;
        this.clock=Objects.requireNonNull(clock);
        this.hostTick=Objects.requireNonNull(hostTick);
        origin=clock.tick();
        pages=store.read(Optional.empty(),0,64).toCompletableFuture();
    }
    private void confined(){
        if(Thread.currentThread()!=thread||stopped)throw new IllegalStateException();
    }
    private boolean hasRoom(){
        // Every scheduled run, even a pending start, may still need a permanent fence.
        int protectedSlots=scheduler.size();
        for(var entry:history.values())if(entry.status().phase()!=Phase.CLOSED)protectedSlots++;
        return protectedSlots<HOT_LIMIT;
    }
    private void remember(Scope scope,Status status){
        history.putLast(status.run(),new Entry(scope,status));
        trimHistory();
    }
    private void trimHistory(){
        // Pending starts reserve capacity but only an accepted start displaces a closed result.
        if(history.size()+scheduler.count(run->run.accepted)<=HOT_LIMIT)return;
        // A fence is an unresolved fact, so only closed runs are evicted.
        for(var it=history.values().iterator();it.hasNext();){
            if(it.next().status().phase()==Phase.CLOSED){it.remove();return;}
        }
    }
    private void recover(){
        if(broken)return;
        try{
            if(tick>=RECOVERY_LIMIT)throw new IllegalStateException("recovery deadline");
            if(pages!=null){
                if(!pages.isDone())return;
                var batch=pages.join();
                if(batch.state()==ReadState.CONFLICT){
                    recovery.clear();
                    history.clear();
                    recoveryRevision=-1;
                    pages=store.read(Optional.empty(),0,64).toCompletableFuture();
                    return;
                }
                if(!readable(batch) || recoveryRevision>=0 && batch.revision()!=recoveryRevision)
                    throw new IllegalStateException("invalid recovery page");
                recoveryRevision=batch.revision();
                for(var row:batch.rows()){
                    if(!world.equals(row.scope().world())||mode!=row.scope().mode())continue;
                    if(row.status().terminal().isPresent()){
                        remember(row.scope(),row.status());
                        if(recorder!=null)recorder.recovered(row.status(),false);
                    }else {
                        var old=row.status();
                        var terminal=end(Shell.INTERRUPTED,Reason.INTERRUPTED,old.stages());
                        var updated=transition(old.run(),old.trace(),Phase.CLOSED,old.stages(),0,terminal);
                        if(recovery.size()>=8192)throw new IllegalStateException("recovery capacity");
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
                if(recorder!=null)recorder.recovered(row.status(),true);
                recovering=null;
            }
            if(recovery.isEmpty())available=true;
            else{
                var row=recovery.element();
                recovering=store.compareAndSet(row.scope(),row,row.revision()-1).toCompletableFuture();
            }
        }catch(RuntimeException e){broken=true;}
    }
    private static boolean readable(ReadResult page){
        return page.failure().isEmpty() && page.rows().size()<=64 &&
            (page.state()==ReadState.FOUND ||
                page.state()==ReadState.MISSING && page.rows().isEmpty() && page.cursor()<0);
    }
    public boolean ready(){return available&&!stopped&&!broken;}
    public void tick(){
        confined();
        hostTick.run();
        tick=clock.tick()-origin;
        if(!available){recover();return;}
        unresolved.removeIf(Run::settle);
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
        require(envelope.form()!=null && bytes(raw)<=2048 && raw.chars().noneMatch(Character::isISOControl));
        if(envelope.form()==Form.CHAT||raw.startsWith("ask ")){
            require(envelope.form()!=Form.CHAT||raw.startsWith("@cc "));
            String text=raw.substring(4);
            require(!text.isBlank()&&bytes(text)<=512);
            return new Request(List.of(Understanding),new Envelope(envelope.form(),text),"freeText");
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
                    require(!pair[1].isBlank() && bytes(pair[1])<=128 &&
                        pair[1].chars().noneMatch(c->Character.isWhitespace(c)||Character.isSpaceChar(c)));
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
        return new Request(route,route.getFirst()==Understanding?envelope:new Intent(Form.COMMAND,operation,key,args,false),operation);
    }
    private CompletionStage<Submission> reject(PrincipalSource source,Reason why){
        if(recorder!=null)recorder.trace(UUID.randomUUID(),UUID.randomUUID()).rejected(why);
        reply(source,"request rejected: "+why);
        return CompletableFuture.completedFuture(new Rejected(why));
    }
    public CompletionStage<Submission> submit(PrincipalSource source,Envelope input){
        confined();
        if(!valid(source))return reject(source,Reason.AUTHORITY_DENIED);
        if(!ready())return reject(source,Reason.STORAGE_UNAVAILABLE);
        Request request;
        if(input==null)return reject(source,Reason.REQUEST_INVALID);
        try{request=parse(input);}catch(IllegalArgumentException|IndexOutOfBoundsException ex){return reject(source,Reason.REQUEST_INVALID);}
        if(!hasRoom())return reject(source,Reason.STORAGE_LIMIT_REACHED);
        Run run=new Run(source,request);
        if(!scheduler.admit(source.principal(),run))return reject(source,Reason.BUDGET_EXHAUSTED);
        try{run.write(transition(run.id,run.trace,Phase.ACTIVE,List.of(),400,null),0);}
        catch(RuntimeException ex){run.fail(Fence.STORAGE);}
        return run.submission;
    }
    public boolean receive(PrincipalSource who,Envelope input){
        confined();
        String raw=input.payload();
        if(raw==null)return false;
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
                run.cancel(Reason.CANCELLED);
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
        final String operation;
        final Recorder.Trace events=recorder==null?null:recorder.trace(id,trace);
        final List<Stage> stages=new ArrayList<>();
        final CompletableFuture<Submission> submission=new CompletableFuture<>();
        Phase phase=Phase.PENDING;
        long generation=1,due,publication;
        boolean accepted;
        Object value;
        Snapshot expected;
        CompletableFuture<Ack> ack;
        CompletableFuture<ReadResult> reread;
        long readRevision=-1;
        Handle<?> waiting;
        Stage pendingStage;
        Fence fence;
        CleanupToken cleanup;
        Reason stopReason;
        boolean stopIssued;
        Run(PrincipalSource source,Request request){
            this.source=source;scope=scope(source,mode);
            route=request.route();value=request.input();operation=request.operation();
        }
        Status current(){
            return phase==Phase.FENCED?fenced(id,trace,stages,deadline-tick,fence):transition(id,trace,phase,stages,deadline-tick,null);
        }
        void write(Status status,long revision){
            expected=new Snapshot(scope,source.epoch(),generation,revision+1,status);
            publication=Math.min(tick+100,deadline);
            ack=store.compareAndSet(scope,expected,revision).toCompletableFuture();
        }
        void finish(Shell shell,Reason reason){
            seal(end(shell,reason,stages));
        }
        void seal(Terminal terminal){
            phase=Phase.CLOSING;
            value=null;
            waiting=null;
            try{write(transition(id,trace,Phase.CLOSED,stages,deadline-tick,terminal),1);}
            catch(RuntimeException ex){fail(Fence.STORAGE);}
        }
        void cancel(Reason why){
            if(events!=null)events.cancelled(why);
            generation++;
            value=null;
            if(waiting==null){
                finish(why==Reason.CANCELLED?Shell.CANCELLED:Shell.FAILED,why);
                return;
            }
            phase=Phase.CLEANUP;
            stages.add(pendingStage);
            stopReason=why;
            cleanup=new CleanupToken(id,generation,Math.min(tick+20,deadline-100));
            due=tick+1;
        }
        void clean(){
            if(tick>cleanup.deadline()){fail(Fence.CLEANUP);return;}
            if(tick<due)return;
            var port=graph.continuation(waiting);
            Step<?> result=stopIssued ? port.pollCleanup(cleanup,waiting) : port.stop(cleanup,waiting);
            stopIssued=true;
            if(result instanceof Waiting<?> pending){
                if(!waiting.equals(pending.handle()) || tick>=cleanup.deadline()){fail(Fence.CLEANUP);return;}
                due=Math.min(cleanup.deadline(),Math.max(tick+1,pending.nextTick()));
                return;
            }
            if(result.stage()==null || result.stage().owner()!=waiting.owner() ||
                    result.stage().sequence()!=waiting.sequence() || result.stage().binding()!=Binding.SIMULATED ||
                    !pendingStage.predecessor().equals(result.stage().predecessor())){
                fail(Fence.CLEANUP);
                return;
            }
            // A Ready work result carries no cleanup generation and may predate cancellation.
            if(!(result instanceof Halt<?> halt)){fail(Fence.CLEANUP);return;}
            Effects effects=halt.failure().effects();
            if(effects.certainty()==Certainty.UNCERTAIN){fail(Fence.UNCERTAIN);return;}
            var receipts=List.copyOf(new LinkedHashSet<>(effects.receipts()));
            if(receipts.size()!=effects.receipts().size())
                effects=new Effects(effects.certainty(),Math.min(effects.confirmed(),receipts.size()),
                    effects.remaining(),receipts);
            var shell=stopReason==Reason.CANCELLED?Shell.CANCELLED:Shell.FAILED;
            seal(new Terminal(shell,Optional.empty(),stopReason,Optional.of(waiting.owner()),Binding.SIMULATED,effects));
        }
        void publish(Status status){
            phase=Phase.CLOSED;
            scheduler.release(source.principal(),this);
            remember(scope,status);
            if(events!=null)events.terminal(status.terminal().orElseThrow());
            reply(source,status.message());
        }
        void fail(Fence cause){
            // A fence is final, except one raised while storage was unavailable: a later read settles it.
            if(phase==Phase.FENCED&&fence!=Fence.UNAVAILABLE)return;
            scheduler.release(source.principal(),this);
            if(!accepted){
                if(events!=null)events.rejected(Reason.STORAGE_UNAVAILABLE);
                submission.complete(new Rejected(Reason.STORAGE_UNAVAILABLE));
                reply(source,"request rejected: storage unavailable");
                return;
            }
            // The fence frees the slot and stays queryable until a read or restart recovery resolves the stored row.
            phase=Phase.FENCED;
            fence=cause;
            var status=current();
            remember(scope,status);
            if(events!=null)events.fenced(cause);
            reply(source,status.message());
        }
        void reconcile(){
            phase=Phase.RECONCILING;
            scan();
        }
        void scan(){
            readRevision=-1;
            reread=read(0);
        }
        CompletableFuture<ReadResult> read(long cursor){
            try{return store.read(Optional.of(scope),cursor,64).toCompletableFuture();}
            catch(RuntimeException ex){return CompletableFuture.failedFuture(ex);}
        }
        /** Reads the stored row back after an uncertain write. True once a read has determined it. */
        boolean readBack(){
            if(reread==null){
                if(tick>=due)scan();
                return false;
            }
            if(!reread.isDone())return false;
            var batch=reread.isCompletedExceptionally()?null:reread.join();
            reread=null;
            if(batch!=null&&batch.state()==ReadState.CONFLICT){scan();return false;}
            if(batch==null||!readable(batch)){due=tick+READ_RETRY;return false;}
            // The rows changed under the scan: start it again.
            if(readRevision>=0&&readRevision!=batch.revision()){scan();return false;}
            readRevision=batch.revision();
            for(var snap:batch.rows()){
                if(snap.scope().equals(scope)&&snap.status().run().equals(id)){
                    if(snap.equals(expected))publish(snap.status());
                    else fail(Fence.STORAGE);
                    return true;
                }
            }
            if(batch.cursor()<0){fail(Fence.STORAGE);return true;}
            reread=read(batch.cursor());
            return false;
        }
        /** Reads again for a run fenced while storage was unavailable. True once it needs no more reads. */
        boolean settle(){
            try{return readBack();}
            catch(RuntimeException ex){
                if(phase!=Phase.FENCED||fence!=Fence.UNAVAILABLE)return true;
                reread=null;
                due=tick+READ_RETRY;
                return false;
            }
        }
        void advance(){
            try{
                if(phase==Phase.CLEANUP){clean();return;}
                if(phase==Phase.RECONCILING){
                    if(!readBack()&&tick>=deadline){
                        // The budget ended with the stored row unread: fence, free the slot, and keep reading.
                        fail(Fence.UNAVAILABLE);
                        unresolved.add(this);
                    }
                    return;
                }
                if(phase==Phase.PENDING||phase==Phase.CLOSING){
                    if(tick>publication||ack.isCompletedExceptionally()){
                        if(accepted)reconcile();else fail(Fence.STORAGE);
                        return;
                    }
                    if(!ack.isDone())return;
                    var answer=ack.join();
                    if(!match(expected,answer))return;
                    if(!answer.committed()){
                        if(accepted && answer.state()==WriteState.UNCERTAIN)reconcile();
                        else fail(Fence.STORAGE);
                        return;
                    }
                    if(phase==Phase.CLOSING){publish(expected.status());return;}
                    phase=Phase.ACTIVE;accepted=true;due=tick+delay;
                    trimHistory();
                    if(events!=null)events.accepted(operation,value instanceof Envelope input?input.form():Form.COMMAND,host);
                    submission.complete(new Accepted(id));
                    reply(source,"accepted run "+id);
                    return;
                }
                if(tick>=deadline-120){cancel(Reason.BUDGET_EXHAUSTED);return;}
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
                long started=events==null?0:System.nanoTime();
                Step<?> step=waiting==null ? graph.invoke(owner,context,value)
                    : graph.continuation(waiting).pollWork(context,waiting);
                long elapsed=events==null?0:System.nanoTime()-started;
                Stage s=step.stage();
                Binding binding=mode==Mode.SIMULATION?Binding.SIMULATED:Binding.UNAVAILABLE;
                if(!link.equals(s.predecessor()) || s.sequence()!=i+1 || s.owner()!=owner || s.previewOnly()!=preview ||
                    s.binding()!=binding || s.output()==null || s.version()!=1 || s.output().equals(trace) ||
                    stages.stream().anyMatch(old->old.output().equals(s.output())))
                    throw new IllegalStateException("invalid stage");
                if(events!=null)events.invoked(step,clock.tick()-origin-tick,elapsed);
                if(step instanceof Waiting<?> pending){
                    Handle<?> handle=pending.handle();
                    if(mode!=Mode.SIMULATION || owner==Resolver || handle.owner()!=owner ||
                        handle.generation()!=generation || handle.sequence()!=context.sequence())
                        throw new IllegalStateException("invalid continuation");
                    waiting=handle;
                    pendingStage=s;
                    value=null;
                    due=Math.max(tick+1,pending.nextTick());
                    return;
                }
                waiting=null;
                stages.add(s);
                if(step instanceof Halt<?> halt){
                    var failure=halt.failure();
                    if(failure.effects().certainty()==Certainty.UNCERTAIN){
                        fail(Fence.UNCERTAIN);
                    }else if(binding==Binding.UNAVAILABLE){
                        finish(Shell.UNAVAILABLE,failure.reason());
                    }else{
                        seal(new Terminal(Shell.FAILED,Optional.of(failure.outcome()),failure.reason(),
                            Optional.of(owner),binding,failure.effects()));
                    }
                }else if(step instanceof Ready<?> ready&&mode==Mode.SIMULATION&&ready.value() instanceof Value sample&&sample.simulated()){
                    value=sample;due=tick+delay;
                    if(stages.size()==route.size())finish(Shell.PREVIEW_COMPLETE,Reason.NONE);
                }else finish(Shell.FAILED,Reason.ARTIFACT_INVALID);
            }catch(RuntimeException ex){
                if(phase==Phase.ACTIVE)finish(Shell.FAILED,Reason.ACTION_FAILED);
                else fail(phase==Phase.CLEANUP?Fence.CLEANUP:Fence.STORAGE);
            }
        }
    }
}
