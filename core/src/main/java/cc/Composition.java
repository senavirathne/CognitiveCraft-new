package cc;

import java.nio.file.Path;
import java.util.*;
import cc.contract.Ports.*;
import cc.contract.Continuation;
import cc.contract.Lookup;
import cc.contract.Cells;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import cc.platform.Lifecycle;
import cc.platform.Recorder;
import cc.adapter.FileStore;
import cc.adapter.HostClock;
import static cc.contract.Types.Component.*;

public final class Composition {
    private static final UUID SAMPLE=new UUID(0,0);
    private Composition(){}
    /**
     * Immutable, identifier-free startup observations for the host thread.
     * Scanned rows belong to the current pass. Remaining is unknown (-1) until
     * the first consistent inventory, then tracks that inventory and later acks.
     * Confirmation means durable settlement, not successful gameplay.
     */
    public record RecoveryProgress(long elapsedTicks,int scannedRows,int confirmed,int remaining,
                                   long lastProgressTick,boolean ready){}
    public static RecoveryProgress recoveryProgress(App app){
        if(!(app instanceof Root root))throw new IllegalArgumentException("unregistered application");
        return root.recoveryProgress();
    }
    /** Latest 64 timeout decisions of this binding, oldest first. Read on the host thread. */
    public static Recorder.TimeoutEvents timeoutEvents(App app){
        if(!(app instanceof Root root))throw new IllegalArgumentException("unregistered application");
        return root.timeoutEvents();
    }
    public static FileStore files(Path path){return new FileStore(path);}
    public static void validate(Mode mode,List<String> bindings){
        Objects.requireNonNull(mode);
        Set<String> required=new HashSet<>();
        for(Component c:Component.values())required.add(c+":"+(mode==Mode.SIMULATION?"SIMULATED":"UNAVAILABLE"));
        if(bindings.size()!=required.size()||!required.equals(Set.copyOf(bindings)))
            throw new IllegalArgumentException("invalid binding graph");
    }
    // An in-process host: each App.tick() is one host tick. A server never composes one.
    public static App bind(UUID world,Host host,Mode mode,int ticks,Player player,Storage storage){
        return bind(world,host,mode,ticks,player,storage,(Telemetry)null);
    }
    public static App bind(UUID world,Host host,Mode mode,int ticks,Player player,Storage storage,Telemetry telemetry){
        if(host!=Host.DRIVER)throw new IllegalArgumentException("unregistered server adapter");
        var clock=new HostClock();
        var recorder=telemetry==null?null:new Recorder(telemetry,mode);
        return root(world,host,mode,ticks,player,storage,clock,clock::advance,recorder);
    }
    // Only the registered file adapter accepts a continuation read on its own worker.
    // Other storage ports can require every call on the host thread.
    static long accessRestorations(Storage storage){
        return storage instanceof FileStore files?files.accessRestorations():0;
    }
    static boolean supportsReadAhead(Storage storage){return storage instanceof FileStore;}
    // The file worker detaches a group on this same submission monitor.
    // Submit one bounded page together, without waiting for any disk I/O.
    static void submitRecoveryPage(Storage storage,int outstanding,Runnable enqueue){
        if(storage instanceof FileStore files){
            // The worker completes individual callbacks after one durable publication.
            // A partial set of replies must not split the next page into smaller writes.
            if(outstanding!=0)return;
            synchronized(files){enqueue.run();}
        }else enqueue.run();
    }
    static Lifecycle.Retention retention(Storage storage){
        return new FileStore.Lookup(storage instanceof FileStore files ? files : null);
    }
    static java.util.concurrent.CompletionStage<ReadResult> recoveryPage(Storage store,long cursor,int limit,
            java.util.concurrent.atomic.AtomicBoolean waitingForStream,Map<UUID,Snapshot> damaged){
        return store instanceof FileStore files ? files.recoveryPage(cursor,limit,waitingForStream,damaged)
            : store.read(Optional.empty(),cursor,limit);
    }
    static java.util.concurrent.CompletionStage<ReadResult> recheck(Storage storage,Map<UUID,Snapshot> positions){
        return ((FileStore)storage).recheck(positions);
    }
    // This token binds a reply to the exact snapshot offered by the owner.
    // Raw storage callers cannot manufacture a successful enrollment.
    public static final class CommandSave {
        private final Snapshot row;
        private CommandSave(Snapshot row){this.row=row;}
        public Snapshot row(){return row;}
    }
    static java.util.concurrent.CompletionStage<cc.execution.pickup.Contract.Confirmation> armPickup(
            FileStore files,Snapshot intent){
        return files.armPickup(new CommandSave(intent));
    }
    static java.util.concurrent.CompletionStage<cc.execution.deposit.Contract.TransferConfirmation> armDeposit(
            FileStore files,Snapshot intent){
        return files.armDeposit(new CommandSave(intent));
    }
    static java.util.concurrent.CompletionStage<Ack> settlement(Storage storage,Snapshot row,long prior,
            java.util.concurrent.atomic.AtomicBoolean readDenied){
        if(row.status().reply().isPresent() && storage instanceof FileStore files)
            return files.command(new CommandSave(row),readDenied);
        return storage instanceof FileStore files ? files.settlement(row.scope(),row,prior,readDenied)
            : storage.compareAndSet(row.scope(),row,prior);
    }
    // Settle by run ID on the file adapter. Other stores keep their existing
    // paged interface and are called only on the host thread.
    static java.util.concurrent.CompletionStage<ReadResult> readSettlement(
            Storage storage,Scope scope,UUID id,long cursor){
        return storage instanceof FileStore files ? files.readRun(scope,id)
            : storage.read(Optional.of(scope),cursor,64);
    }
    // A host that steps its own clock, such as a game server.
    public static App bind(UUID world,Host host,Mode mode,int ticks,Player player,Storage storage,Clock clock){
        Recorder recorder=null;
        if(host==Host.SERVER){
            requireServerAdapters(player,storage,clock);
            recorder=((FileStore)storage).recorder(mode);
        }
        return root(world,host,mode,ticks,player,storage,clock,()->{},recorder);
    }
    public static App bindLearningServer(UUID world, Mode mode, int ticks, Player player, Storage storage, Clock clock,
                                         cc.research.providers.LocalModel model) {
        requireServerAdapters(player, storage, clock);
        if (mode != Mode.PRODUCTION || ticks < 1 || ticks > 20) throw new IllegalArgumentException("invalid learning host");
        return new Root(world, Host.SERVER, mode, ticks, player, storage, clock, () -> {}, new Graph(mode),
            ((FileStore) storage).recorder(mode), Objects.requireNonNull(model));
    }

    // CC-4: a server binds only its registered release adapters, in both modes, before it uses any.
    private static void requireServerAdapters(Player player,Storage storage,Clock clock){
        if(!(storage instanceof FileStore)||!named(player,"cc.FabricPlayer")||!named(clock,"cc.ServerClock"))
            throw new IllegalArgumentException("unregistered server adapter");
    }
    // FabricPlayer and ServerClock live in the fabric module, which core cannot import.
    private static boolean named(Object adapter,String type){return adapter!=null&&adapter.getClass().getName().equals(type);}
    private static App root(UUID world,Host host,Mode mode,int ticks,Player player,Storage storage,
                            Clock clock,Runnable hostTick,Recorder recorder){
        if(ticks<1||ticks>20)throw new IllegalArgumentException("invalid delay");
        return new Root(world,host,mode,ticks,player,storage,clock,hostTick,new Graph(mode),recorder);
    }
    public static App bindDriver(UUID world,Mode mode,int ticks,Player player,Storage storage,
                                 Map<Component,Object> ports){
        if(mode!=Mode.SIMULATION || ticks<1 || ticks>20)
            throw new IllegalArgumentException("invalid driver configuration");
        var clock=new HostClock();
        return new Root(world,Host.DRIVER,mode,ticks,player,storage,clock,clock::advance,new Graph(ports),null);
    }
    public static void requireReal(Value input){
        if(input==null || input.simulated())throw new IllegalArgumentException("simulated value");
        switch(input){
            case Resolution r -> requireReal(r.inventory());
            case Inventory i -> requireReal(i.scope());
            case Scoped s -> requireReal(s.intent());
            default -> { }
        }
    }
    public static Intent exampleIntent(){return new Intent(Form.COMMAND,"work","sample",Map.of(),true);}
    public static Scoped exampleScope(){return new Scoped(exampleIntent(),SAMPLE,SAMPLE,false,0,true);}
    public static Inventory exampleInventory(){return new Inventory(exampleScope(),true,"preview",List.of(),false,false,true);}
    public static Resolution resolution(Route route){return new Resolution(exampleInventory(),route,List.of(),Optional.empty(),0,true);}
    public static Assignment assignment(){return new Assignment(SAMPLE,SAMPLE,List.of(),0,0,0,true,true);}
    public abstract static class Response {
        private final Component owner;
        private final Binding binding;
        protected Response(Component owner,Binding binding){this.owner=owner;this.binding=binding;}
        protected <T> Step<T> answer(Context c,T payload){
            Stage stage=new Stage(owner,binding,c.sequence(),binding==Binding.REAL?"command":binding==Binding.SIMULATED?"preview":"unsupported",
                UUID.randomUUID(),c.predecessor(),UUID.randomUUID(),binding==Binding.REAL?2:1,c.tick()-c.budget().start(),c.preview());
            if(binding==Binding.UNAVAILABLE)
                return new Halt<>(new Failure(Route.UNSUPPORTED_RUNTIME,Reason.UNSUPPORTED_RUNTIME,Lifecycle.NONE),stage);
            return new Ready<>(Objects.requireNonNull(payload),stage);
        }
    }
    public abstract static class Immediate extends Response {
        protected Immediate(Component owner,Binding binding){super(owner,binding);}
        public <T> Step<T> pollWork(Context c,Handle<T> h){throw new IllegalStateException("unknown handle");}
        public <T> Step<T> stop(CleanupToken t,Handle<T> h){throw new IllegalStateException("unknown handle");}
        public <T> Step<T> pollCleanup(CleanupToken t,Handle<T> h){throw new IllegalStateException("unknown handle");}
    }
    /**
     * The bounded driver mocks give constant replies. Their replies can veto an
     * inspection but cannot supply a request, a real finding or an actor.
     * Keep the original structured arguments only for this in-memory run.
     */
    static final class Inspection {
        private final UUID run;
        private final long generation;
        private final Scope scope;
        private final Intent request;
        private Inventory review;

        Inspection(UUID run,long generation,Scope scope,Intent input){
            this.run=run;
            this.generation=generation;
            this.scope=scope;
            this.request=new Intent(input.form(),input.operation(),input.key(),input.arguments(),true,input.purpose());
        }

        void verifyRecord(Context now, Scoped subject) {
            if (!run.equals(now.run()) || generation != now.generation() || !scope.equals(now.scope())
                    || !request.equals(subject.intent()) || !scope.domain().equals(subject.domain()))
                throw new IllegalStateException("foreign record request");
        }

        private Inventory view(Inventory prior){
            var subject=prior.scope();
            if(!prior.simulated() || !subject.simulated() || !subject.intent().simulated() ||
                    subject.permitted() || !prior.pins().isEmpty() || prior.reply().isPresent() ||
                    subject.reply().isPresent())throw new IllegalStateException("unsafe preview inventory");
            var dry=new Scoped(request,scope.domain(),null,false,subject.revision(),true);
            // Neither a shared record nor a hypothetical search proves a real gap.
            return new Inventory(dry,false,prior.support(),List.of(),false,false,true);
        }

        Value input(Component owner,Context context,Object previous){
            if(!context.preview() || scope.mode()!=Mode.SIMULATION || !scope.equals(context.scope()) ||
                    !run.equals(context.run()) || generation!=context.generation())
                throw new IllegalStateException("stale preview");
            var op=request.operation();
            if(owner==Component.Research && previous instanceof Resolution r){
                if(!Set.of("teach","plan","strategy").contains(op) || review!=null || !r.simulated() ||
                        r.pin().isPresent() || !r.inventory().complete() ||
                        !(r.route()==Route.RESOLVED && r.reasons().isEmpty() ||
                          r.route()==Route.MISSING_IMPLEMENTATION && r.reasons().equals(List.of(Reason.KNOWLEDGE_REQUIRED))))
                    throw new IllegalStateException("ineligible hypothetical review");
                review=view(r.inventory());
                return new Resolution(review,Route.MISSING_IMPLEMENTATION,List.of(Reason.KNOWLEDGE_REQUIRED),
                    Optional.empty(),r.revision(),true);
            }
            if(owner==Component.Coordination && previous instanceof Inventory records &&
                    (op.equals("history") || op.equals("share")))
                return new Resolution(view(records),Route.RESOLVED,List.of(),Optional.empty(),0,true);
            if(previous instanceof Assessment result && review!=null && result.simulated() &&
                    !result.recommend() && result.allowance()==0 && result.evidence()!=null && result.candidate()!=null){
                Inventory reviewed=review;
                review=null;
                if(owner==Component.Coordination && (op.equals("plan") || op.equals("strategy")))
                    return new Resolution(reviewed,Route.RESOLVED,List.of(),Optional.empty(),0,true);
                if(owner==Component.Execution && op.equals("teach"))
                    return new Assignment(context.predecessor(),null,List.of(),0,generation,0,true,true);
            }
            throw new IllegalStateException("unexpected preview transfer");
        }
    }

    private static final class ReadAssignment extends Immediate {
        ReadAssignment(Component owner){super(owner,Binding.REAL);}
        Step<Optional<Cells.Claim>> acquire(Context now,Cells.Plan plan,
                cc.coordination.directassignment.Contract leases){
            return answer(now,leases.claim(plan,now));
        }
    }
    static final class Graph {
        private final cc.coordination.directassignment.Real assignments = new cc.coordination.directassignment.Real();
        final cc.coordination.directassignment.Contract leases = assignments;
        final cc.contract.Learning.Coordinator learnedLeases = assignments;
        Optional<cc.execution.movement.Contract.Navigator> motion(Context now,Cells.Proof proof,
                cc.execution.movement.Contract.Ticket ticket,FileStore files,World world){
            var claim=proof.claim();
            var plan=claim.plan();
            var read=plan.request().authorized();
            var sample=proof.observed();
            var query=sample.read();
            if(!leases.held(claim) || !current(plan,files) || !plan.trial() || !plan.program().movesSource() ||
                !ticket.matches(now) || !ticket.trace().equals(read.context().predecessor()) ||
                !ticket.grant().equals(read.grant()) || !ticket.pin().equals(plan.program().pin()) ||
                !Lookup.sameRun(now,claim.context(),5,now.predecessor()) ||
                !Lookup.sameRun(query.context(),read.context(),1,ticket.trace()) || query.context().tick()!=now.tick() ||
                !query.intent().equals(read.intent()) || !query.grant().equals(read.grant()) ||
                !query.subject().equals(read.subject()) || !sample.source() || !sample.point().equals(read.grant().first()) ||
                proof.witness()==sample || proof.witness().read()!=query || !sample.equals(proof.witness()))
                return Optional.empty();
            return world.navigation(ticket,sample);
        }
        cc.execution.harvest.Contract.Report harvest(Context now,Cells.Proof proof,
                cc.execution.harvest.Contract.Ticket ticket,FileStore files,World world,
                java.util.function.BooleanSupplier approved,
                java.util.function.Consumer<cc.execution.pickup.Contract.Carrier> capture){
            return new cc.execution.harvest.Real(ticket,now,proof,world,
                ()->leases.held(proof.claim()) && current(proof.claim().plan(),files) && approved.getAsBoolean(),capture).execute();
        }
        cc.execution.harvest.Contract.Report boundedHarvest(Context now,Cells.Claim claim,
                cc.contract.DeliveryProgress.Demand demand,cc.contract.DeliveryProgress.Continuation following,
                FileStore files,World world,java.util.function.BooleanSupplier approved,
                java.util.function.Consumer<cc.execution.pickup.Contract.Carrier> capture){
            var ticket=following==null?demand.firstTicket():following.ticket();
            var plan=claim.plan();
            var denied=new cc.execution.harvest.Contract.Report(ticket,cc.execution.harvest.Contract.Outcome.DENIED);
            if(!plan.trial() || !demand.grant().equals(plan.request().authorized().grant()) ||
                !demand.pin().equals(plan.program().pin()) || !files.supportsTwoCellDelivery(demand.grant()) ||
                !ticket.matches(now))return denied;
            java.util.function.Predicate<Cells.Claim> active=owned->
                leases.held(owned) && current(owned.plan(),files) && approved.getAsBoolean();
            return new cc.execution.irinterpreter.Real(active).boundedSource(now,claim,world,ticket.grant())
                .map(proof->cc.execution.harvest.Real.bounded(demand,following,now,proof,world,
                    ()->active.test(claim),capture).execute()).orElse(denied);
        }
        boolean current(Cells.Plan plan,FileStore files){
            var catalog=files.catalog();
            var request=plan.request();
            if(!catalog.authorized(request) || plan.expected()!=catalog.revision())return false;
            var policy=files.policy(request.authorized().grant()).orElse(null);
            if(policy==null || !plan.program().pin().equals(policy.pin()))return false;
            var method=catalog.method(request);
            return plan.trial()?method.isEmpty() && policy.proposal().filter(plan.program()::equals).isPresent():
                method.filter(row->row.program().equals(plan.program()) && row.decision().equals(plan.decision())).isPresent();
        }
        private final EnumMap<Component,Object> ports=new EnumMap<>(Component.class);
        private final boolean simulation;
        private final cc.domain.Real.RecordScope recordScope;
        private final cc.knowledge.Real.RecordReview recordReview;

        boolean records(Inspection request) {
            return recordScope != null && request != null && cc.knowledge.Real.RecordReview.supports(request.request);
        }

        Graph(Map<Component,Object> supplied){
            recordScope = null;
            recordReview = null;
            simulation=true;
            if(supplied==null || !supplied.keySet().equals(EnumSet.allOf(Component.class)))
                throw new IllegalArgumentException("incomplete graph");
            ports.putAll(supplied);
            for(Component c:Component.values()){
                Object port=ports.get(c);
                boolean valid=switch(c){
                    case Domain -> port instanceof cc.domain.Domain;
                    case Understanding -> port instanceof cc.understanding.Understanding;
                    case Knowledge -> port instanceof cc.knowledge.Knowledge;
                    case Resolver -> port instanceof cc.resolver.Resolver;
                    case Research -> port instanceof cc.research.Research;
                    case Coordination -> port instanceof cc.coordination.Coordination;
                    case Execution -> port instanceof cc.execution.Execution;
                };
                if(!valid || port instanceof Response r && r.binding!=Binding.SIMULATED)
                    throw new IllegalArgumentException("invalid driver port");
            }
        }
        Graph(Mode mode){
            boolean sim=mode==Mode.SIMULATION;
            simulation=sim;
            recordScope = sim ? new cc.domain.Real.RecordScope() : null;
            recordReview = new cc.knowledge.Real.RecordReview(mode);
            ports.put(Domain,sim?new cc.domain.Simulated():new cc.domain.Unavailable());
            ports.put(Understanding,sim?new cc.understanding.Simulated():new cc.understanding.Unavailable());
            ports.put(Knowledge,sim?new cc.knowledge.Simulated():new cc.knowledge.Unavailable());
            ports.put(Resolver,sim?new cc.resolver.Simulated():new cc.resolver.Unavailable());
            ports.put(Research,sim?new cc.research.Simulated():new cc.research.Unavailable());
            ports.put(Coordination,sim?new cc.coordination.Simulated():new cc.coordination.Unavailable());
            ports.put(Execution,sim?new cc.execution.Simulated():new cc.execution.Unavailable());
            validate(mode,ports.entrySet().stream().map(e->e.getKey()+":"+((Response)e.getValue()).binding).toList());
        }
        // The two registered L1 bindings have no effect authority. A replaceable execution
        // boundary needs an acknowledged open intent before it may receive the assignment.
        boolean needsIntent(){
            return !(ports.get(Execution) instanceof cc.execution.Simulated)
                && !(ports.get(Execution) instanceof cc.execution.Unavailable);
        }
        Continuation<?> continuation(Handle<?> handle){
            Object owner=ports.get(handle.owner());
            if(!simulation || handle.owner()==Resolver || !(owner instanceof Continuation<?> port))
                throw new IllegalStateException("no continuation");
            return port;
        }
        Lookup.Support support(){
            // A new executor must independently establish its capability envelope.
            return ports.get(Execution) instanceof cc.execution.Unavailable
                ? Lookup.Support.ABSENT : Lookup.Support.UNKNOWN;
        }
        boolean handles(Object input,Storage storage){
            if(simulation || !(storage instanceof FileStore files) || !(input instanceof Intent intent))return false;
            if(intent.purpose()==Action.REQUEST)
                return cc.contract.Tasks.request(intent) && files.registered(intent.key());
            return !(intent.purpose() instanceof Naming);
        }
        Step<?> command(Component owner,Context context,Object value,PrincipalSource source,
                        Player player,Storage storage,Host host){
            if(!simulation && !context.preview() && host==Host.SERVER && storage instanceof FileStore files){
                if((owner==Coordination || owner==Research) && value instanceof Cells.Plan plan){
                    if(!current(plan,files))throw new IllegalArgumentException("superseded plan");
                    return new ReadAssignment(owner).acquire(context,plan,leases);
                }
                if(owner==Execution && value instanceof Cells.Claim claim && player instanceof World world){
                    var interpreter=new cc.execution.irinterpreter.Real(c->leases.held(c) && current(c.plan(),files));
                    return claim.plan().program().readsInventory()
                        ?interpreter.readInventory(context,claim,world):interpreter.execute(context,claim,world);
                }
                if(owner==Knowledge && value instanceof Lookup.Request request)
                    return new cc.knowledge.Real(files.catalog()).lookup(context,request);
                if(owner==Resolver && value instanceof Lookup.Input input)
                    return new cc.resolver.Real().resolve(context,input);
            }
            requireReal((Value)value);
            if(simulation || context.preview())throw new IllegalArgumentException("command mode");
            return switch(owner){
                case Domain -> new cc.domain.Real(source,host==Host.SERVER?(EntityAccess)player:null,
                    (FileStore)storage).scope(context,(Intent)value);
                case Knowledge -> new cc.knowledge.Real().lookup(context,(Scoped)value);
                default -> throw new IllegalArgumentException("command route");
            };
        }
        Step<?> invoke(Component component,Context c,Object input){
            Object port=ports.get(component);
            if(!simulation){
                if(c.preview())throw new IllegalStateException("invalid preview");
                if(input instanceof Value value)requireReal(value);
            }
            // Explicitly supplied Driver ports remain independent contract controls.
            if (recordScope != null) {
                if (component == Domain && input instanceof Intent intent
                        && cc.knowledge.Real.RecordReview.supports(intent))
                    return recordScope.inspect(c, intent);
                if (component == Knowledge && input instanceof Scoped subject
                        && cc.knowledge.Real.RecordReview.supports(subject.intent()))
                    return recordReview.lookup(c, subject);
            }
            return switch(component){
                case Understanding -> ((cc.understanding.Understanding)port).interpret(c,(Envelope)input);
                case Domain -> ((cc.domain.Domain)port).scope(c,(Intent)input);
                case Knowledge -> ((cc.knowledge.Knowledge)port).lookup(c,(Scoped)input);
                case Resolver -> ((cc.resolver.Resolver)port).resolve(c,(Inventory)input);
                case Research -> ((cc.research.Research)port).evaluate(c,(Resolution)input);
                case Coordination -> ((cc.coordination.Coordination)port).assign(c,(Resolution)input);
                case Execution -> ((cc.execution.Execution)port).execute(c,(Assignment)input);
            };
        }
    }
}
