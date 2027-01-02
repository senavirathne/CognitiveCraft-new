package cc;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.nio.charset.StandardCharsets;
import cc.contract.Types.*;
import cc.execution.movement.Contract;
import cc.execution.movement.Contract.Ticket;
import cc.execution.movement.Contract.Report;
import cc.contract.Tasks;
import cc.contract.Lookup;
import cc.contract.Cells;
import cc.contract.DeliveryProgress;
import cc.contract.LearnedArtifact;
import cc.contract.LearnedExecution;
import cc.contract.LearnedWork;
import cc.contract.LearnedTrial;
import cc.contract.Learning;
import cc.execution.movement.Learned;
import cc.execution.movement.BatchRoute;
import cc.execution.deposit.LearnedDeposit;
import cc.execution.deposit.BatchDeposit;
import cc.research.generationrequest.Contract.Fact;
import cc.research.generationrequest.Contract.Format;
import cc.research.generationrequest.Contract.Operation;
import cc.research.generationrequest.OrderedCursor;
import cc.research.providers.LocalModel;
import cc.adapter.FileStore;
import cc.execution.deposit.Contract.TransferConfirmation;
import cc.execution.deposit.Contract.TransferOutcome;
import cc.execution.deposit.Contract.TransferReport;
import cc.execution.deposit.Contract.TransferTicket;
import cc.contract.Outcomes.*;
import cc.contract.Ports.*;
import cc.platform.Lifecycle;
import cc.platform.Recorder;
import cc.platform.Recorder.TimeoutActivity;
import cc.platform.Recorder.TimeoutLimit;
import cc.platform.Recorder.WorkUnit;
import cc.platform.Scheduler;
import static cc.contract.Types.Component.*;
import static cc.platform.Context.match;
import static cc.platform.Context.scope;
import static cc.platform.Lifecycle.*;

final class Root implements App {
    private record Request(List<Component> route,Object input,String operation,Intent structured){}
    private record Entry(Scope scope,Status status,boolean admissionUnconfirmed){}
    private enum LearningStep { PREPARING, ACTIVATING, QUEUED, CALL_INTENT, RESPONSE, RESULT }
    private enum DeliveryStep {
        DECLARED, HARVEST, PICKUP_ARMED, PICKUP, DEPOSIT_ARMED, DEPOSIT, RECEIPT, SOURCE_RESERVED
    }
    private final UUID world;
    private final Host host;
    private final Mode mode;
    private final int delay;
    private final Player player;
    private final Storage store;
    private final Retention retention;
    private final Composition.Graph graph;
    private final Clock clock;
    // Runs before each clock read: steps an in-process clock. A server steps its own.
    private final Runnable hostTick;
    private final long origin;
    private final Recorder recorder;
    private final LocalModel model;
    private final Recorder.TimeoutBuffer timeouts=new Recorder.TimeoutBuffer();
    Recorder.TimeoutEvents timeoutEvents(){
        confined();
        return timeouts.snapshot();
    }
    // One high-water mark per authenticated player for this binding. A delayed
    // join must not revive a departed connection or its pending submission.
    private record Session(long epoch,boolean connected){}
    // Serialize competing offers until the existing writer has settled the first.
    private final Map<UUID,UUID> settledTransfers = new HashMap<>();
    private void holdMotion(UUID actor) {
        settledTransfers.remove(actor);
        uncertainMotion.add(actor);
    }
    private void restoreHold(UUID actor, UUID run) {
        var state = store instanceof FileStore files ? files.transferState(run) : FileStore.TransferState.BLOCKED;
        if (state == FileStore.TransferState.FOLLOWED) return;
        if (state == FileStore.TransferState.RECHECK) {
            if (uncertainMotion.add(actor)) settledTransfers.put(actor, run);
            else if (!run.equals(settledTransfers.get(actor))) settledTransfers.remove(actor);
        } else holdMotion(actor);
    }
    private final Set<UUID> uncertainMotion=new HashSet<>();
    private final Map<UUID,UUID> enrolling=new HashMap<>();
    private final Map<UUID,Session> sessions=new HashMap<>();
    private static final int HOT_LIMIT=64;
    // Closed and fenced runs, oldest first.
    private final SequencedMap<UUID,Entry> history=new LinkedHashMap<>();
    private final Scheduler<Run> scheduler=new Scheduler<>();
    private final Map<UUID,Run> learners = new LinkedHashMap<>();
    private final Thread thread=Thread.currentThread();
    private final Queue<Snapshot> recovery=new ArrayDeque<>();
    // Independent of the 64-entry status window. Rebuilt during the all-page scan.
    private final Set<UUID> receipts=new HashSet<>();
    // These observations may overlap earlier receipts. They confer no credit but preclude future reuse.
    private final Set<UUID> uncertainDrops=new HashSet<>();
    private boolean unavailable(UUID id){return receipts.contains(id) || uncertainDrops.contains(id);}
    private void hold(cc.execution.harvest.Contract.Report report){
        holdMotion(report.ticket().grant().actor());
        report.change().ifPresent(c->c.drops().forEach(d->uncertainDrops.add(d.entity())));
    }
    // Each unresolved save owns a protected status or a private pending-start slot.
    private final List<Run> unresolved=new ArrayList<>(HOT_LIMIT);
    private static final int READ_AHEAD_PAGES=8;
    private record Scan(CompletableFuture<ReadResult> first,CompletableFuture<List<ReadResult>> ahead){}
    private Scan pages;
    // Observations never authorize a write, renew a window or change readiness.
    private final StartupMeter meter=new StartupMeter();
    private final class StartupMeter {
        final Set<UUID> credited=new HashSet<>();
        final List<UUID> readback=new ArrayList<>();
        int confirmed,remaining=-1;
        long last,finished;
        void confirm(UUID run){
            if(credited.add(run)){
                confirmed++;
                last=tick;
            }
        }
        void inventory(){
            if(remaining<0)last=tick;
            remaining=recovery.size();
            readback.forEach(this::confirm);
            readback.clear();
        }
        void finish(){
            finished=tick;
            credited.clear();
        }
    }
    Composition.RecoveryProgress recoveryProgress(){
        confined();
        return new Composition.RecoveryProgress(available?meter.finished:tick,scanned,meter.confirmed,
            meter.remaining,meter.last,ready());
    }
    private AtomicBoolean waitingForStream;
    private boolean checkingStream;
    private record Closing(Snapshot row,CompletableFuture<Ack> ack){}
    private final Queue<Closing> closing=new ArrayDeque<>();
    // Exact proposals since the preceding stable inventory. A later scan can
    // prove completion even after a whole batch lost its acknowledgements.
    private final Map<UUID,Snapshot> proposed=new HashMap<>();
    private int verifiedClosures;
    private Set<UUID> reported=new HashSet<>();
    private long retryAt,pageBy;
    private final RecoveryWindow startup;
    private int scanned,privateFences;
    // Each startup scan owns a distinct collection. The worker fills it before
    // the last page completes. Only the host uses it after startup.
    private SequencedMap<UUID,Snapshot> damaged=new LinkedHashMap<>();
    private final Map<UUID,RecoveryWindow> repairs=new HashMap<>();
    private CompletableFuture<ReadResult> rechecking;
    private final Map<UUID,Snapshot> checking=new LinkedHashMap<>();
    private long checkAt;
    // tick counts the bound clock from its reading at bind.
    private long tick,recoveryRevision=-1;
    private static final long RECOVERY_LIMIT=400,READ_RETRY=20;
    private boolean available,stopped,broken,clockFenced;

    Root(UUID world,Host host,Mode mode,int delay,Player player,Storage store,Clock clock,Runnable hostTick,
         Composition.Graph graph,Recorder recorder){
        this(world, host, mode, delay, player, store, clock, hostTick, graph, recorder, null);
    }

    Root(UUID world, Host host, Mode mode, int delay, Player player, Storage store, Clock clock, Runnable hostTick,
         Composition.Graph graph, Recorder recorder, LocalModel model) {
        this.model = model;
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
        startup=new RecoveryWindow(0);
        retention=Composition.retention(store);
        retention.watch(world,mode,Set.of());
        readPage(0);
    }
    private void confined(){
        if(Thread.currentThread()!=thread||stopped)throw new IllegalStateException();
    }
    private int protectedSlots(){
        // The writer and the host can both hold the same position. Start with
        // verified obligations and add only those still held solely by the host.
        var positions=retention.reservations();
        int count=positions.count();
        if(count>HOT_LIMIT)return count;
        count+=scheduler.count(run->!positions.includes(run.id));
        for (var run : learners.values()) if (!positions.includes(run.id)) count++;
        for(var run:unresolved)if(!run.accepted && !positions.includes(run.id))count++;
        for(var entry:history.values()){
            var status=entry.status();
            if(!positions.includes(status.run()) && positions.reserved(status))count++;
        }
        // A damaged private row has no public ID. Its internal lookup key
        // may already be among the writer's protected positions.
        count+=privateFences;
        if(privateFences>0)for(var item:damaged.entrySet())
            if(item.getValue().status().run()==null && positions.includes(item.getKey()))count--;
        return count;
    }
    private void remember(Scope scope,Status status){
        remember(scope,status,false);
    }
    private void remember(Scope scope,Status status,boolean admissionUnconfirmed){
        history.putLast(status.run(),new Entry(scope,status,admissionUnconfirmed));
        trimHistory();
    }
    private boolean retained(Entry entry){
        return retention.retained(entry.scope(),entry.status());
    }
    private void trimHistory(){
        // File age and lookup order may differ. Spend expired positions before
        // displacing any surviving answer. Fences are never pruned here.
        // Until the complete startup inventory is verified, the scan itself
        // owns these reservations. Never release a temporary storage fence.
        Reservations positions=available ? retention.reservations() : Lifecycle::reserved;
        if(available)history.values().removeIf(entry->!retained(entry) && !positions.reserved(entry.status()));
        // Pending starts reserve capacity but only an accepted start displaces a closed result.
        if(history.size()+scheduler.count(run->run.accepted)+learners.size()<=HOT_LIMIT)return;
        // A fence is an unresolved fact, so only closed runs are evicted.
        for(var it=history.values().iterator();it.hasNext();){
            if(!positions.reserved(it.next().status())){it.remove();return;}
        }
    }
    /** A new scan does not create a fresh settlement budget. Only a current
     * observation of the failed prerequisite can reopen it. No route runs here. */
    private final class RecoveryWindow {
        long until,view=-1,access=Composition.accessRestorations(store);
        final AtomicBoolean readDenied=new AtomicBoolean();
        boolean unreadable,writing;
        // Diagnostic deduplication only. The existing owner alone can change until.
        long reportedUntil=-1;
        boolean firstExpiry(){
            if(tick<until || reportedUntil==until)return false;
            reportedUntil=until;
            return true;
        }
        RecoveryWindow(long start){until=start+RECOVERY_LIMIT;}
        CompletionStage<Ack> save(Snapshot row,long prior){
            return Composition.settlement(store,row,prior,readDenied);
        }
        boolean observe(ReadResult page){
            if(page==null){unreadable=true;return false;}
            if(page.revision()<view)return false;
            view=page.revision();
            if(!readable(page)){
                if(page.state()==ReadState.UNAVAILABLE)unreadable=true;
                return false;
            }
            return true;
        }
        void verified(){
            // A verified inventory or exact scoped read also restores a read
            // denied inside this window's CAS. It cannot prove a write landed.
            long now=Composition.accessRestorations(store);
            boolean restoredRead=readDenied.getAndSet(false);
            if(!writing && unreadable || writing && (now>access || restoredRead))until=tick+RECOVERY_LIMIT;
            access=now;
            unreadable=false;
        }
    }
    private void readPage(long cursor){
        pageBy=tick+RECOVERY_LIMIT;
        var waiting=new AtomicBoolean();
        waitingForStream=waiting;
        try{
            // Completion of the original read is observable before any dependent
            // callbacks run. A single page must never wait for such a callback.
            var first=Composition.recoveryPage(store,cursor,HOT_LIMIT,waiting,damaged).toCompletableFuture();
            boolean readAhead=tick<startup.until || checkingStream && cursor!=0 && !startup.writing;
            var ahead=readAhead && Composition.supportsReadAhead(store)
                ?readPages(first,READ_AHEAD_PAGES,waiting,damaged,new ArrayList<>(READ_AHEAD_PAGES)):null;
            pages=new Scan(first,ahead);
        }catch(RuntimeException ex){pages=new Scan(CompletableFuture.failedFuture(ex),null);}
    }
    // One outstanding page on the original worker. Keep the buffer local to
    // this scan. Only the host credits observations or issues settlements.
    private CompletableFuture<List<ReadResult>> readPages(CompletableFuture<ReadResult> current,
            int limit,AtomicBoolean waiting,Map<UUID,Snapshot> scan,List<ReadResult> results){
        return current.thenCompose(page->{
            results.add(page);
            if(results.size()>=limit || page==null || !readable(page) || page.cursor()<0
                    || page.revision()!=results.getFirst().revision())
                return CompletableFuture.completedFuture(results);
            // Only open rows can use deeper read-ahead. Retain the original
            // bound for restoring answers and receipts, and hand a page of
            // diagnostics to the host before the next telemetry drain.
            int nextLimit=limit;
            if(page.rows().stream().anyMatch(r->r.status().terminal().isPresent()
                    || r.status().phase()==Phase.FENCED)){
                nextLimit=Math.min(limit,recorder==null?2:1);
                if(results.size()>=nextLimit)return CompletableFuture.completedFuture(results);
            }
            var next=Composition.recoveryPage(store,page.cursor(),HOT_LIMIT,waiting,scan);
            return readPages(next.toCompletableFuture(),nextLimit,waiting,scan,results);
        });
    }
    private void rescan(){
        // Restart only the inventory. A fresh read observes the outcome of prior CAS operations.
        pages=null;
        checkingStream=false;
        recovery.clear();
        receipts.clear();
        closing.clear();
        history.clear();
        damaged=new LinkedHashMap<>();
        meter.readback.clear();
        scanned=privateFences=verifiedClosures=0;
        recoveryRevision=-1;
        retryAt=tick+READ_RETRY;
    }
    private Snapshot interrupted(Snapshot row){
        if(store instanceof cc.adapter.FileStore files){
            var recovered=files.recoveredDelivery(row);
            if(recovered.isPresent())return recovered.get();
        }
        return new Snapshot(row.scope(),row.epoch()+1,row.generation()+1,row.revision()+1,
            Lifecycle.interrupt(row.status(),false));
    }
    private void restore(Snapshot row,boolean interrupted){
        if(Lifecycle.refused(row.status()))return;
        row.status().delivery().ifPresent(delivery->{
            if(delivery.remaining()>0)restoreHold(delivery.actor(), row.status().run());
            if(interrupted)receipts.addAll(delivery.receipts());
        });
        // Keep the saved terminal distinct from a temporary storage fence.
        // Its private presentation is derived only at the owner boundary.
        row.status().motion().filter(r->r.outcome()==Contract.Outcome.UNCERTAIN)
            .ifPresent(r->holdMotion(r.ticket().grant().actor()));
        row.status().harvest().filter(h->h.outcome()==cc.execution.harvest.Contract.Outcome.UNCERTAIN)
            .ifPresent(this::hold);
        row.status().pickup().filter(p->p.outcome()==cc.execution.pickup.Contract.Outcome.UNCERTAIN)
            .ifPresent(p->{hold(p.ticket().origin());uncertainDrops.add(p.ticket().operation());});
        row.status().deposit().filter(p->p.outcome()==cc.execution.deposit.Contract.TransferOutcome.UNCERTAIN)
            .ifPresent(p->{hold(p.ticket().pickup().ticket().origin());uncertainDrops.add(p.ticket().operation());});
        remember(row.scope(),row.status());
        if(history.size()>HOT_LIMIT){broken=true;return;}
        var id=row.status().run();
        if(recorder!=null && reported!=null && (!available || damaged.containsKey(id))
                && reported.size()<8192 && reported.add(id))
            recorder.recovered(row.status(),interrupted);
    }
    // Snapshot the pending activity before a failed attempt clears its scan.
    // Let an exact confirmation on the final eligible turn win first.
    private void observeStartup(){
        if(broken)return;
        long cutoff=startup.until;
        boolean expired=startup.firstExpiry();
        boolean pageExpired=pages!=null && tick>pageBy && pageBy!=cutoff;
        long readCutoff=pageBy;
        var activity=pages!=null || (closing.isEmpty() && recovery.isEmpty())
            ?TimeoutActivity.STARTUP_SCAN:TimeoutActivity.STARTUP_CLOSE;
        recover();
        if(expired && (tick>cutoff || !available && !broken)){
            var limit=meter.last<=cutoff-RECOVERY_LIMIT?TimeoutLimit.NO_PROGRESS:TimeoutLimit.HARD_DEADLINE;
            timeouts.record(limit,activity,null,tick,cutoff,meter.last,WorkUnit.CLOSURES,
                meter.confirmed,meter.remaining,true);
        }else if(pageExpired){
            timeouts.record(TimeoutLimit.OPERATION_WAIT,TimeoutActivity.STARTUP_SCAN,null,tick,
                readCutoff,meter.last,WorkUnit.CLOSURES,meter.confirmed,meter.remaining,true);
        }
    }
    private void recover(){
        if(broken||tick<retryAt)return;
        if(retryAt!=0){
            retryAt=0;
            readPage(0);
        }
        // A late acknowledgement requires a new authoritative read even if it
        // says the write landed. Never extend the original startup measurement.
        if(tick>startup.until && !closing.isEmpty()){rescan();return;}
        if(pages!=null && tick>pageBy){startup.unreadable=true;rescan();return;}
        try{
            if(pages!=null){
                if(!pages.first().isDone())return;
                var first=pages.first().join();
                List<ReadResult> results;
                if(pages.ahead()!=null && readable(first) && first.cursor()>=0){
                    if(!pages.ahead().isDone())return;
                    results=pages.ahead().join();
                }else results=List.of(first);
                for(var batch:results){
                    // Only a surviving publication can identify a missing stream.
                    // The signal permits a paced observation, never a write.
                    if(batch.state()==ReadState.CORRUPT||batch.state()==ReadState.UNSUPPORTED_VERSION){
                        if(waitingForStream.get()){
                            startup.unreadable=true;
                            rescan();
                            checkingStream=true;
                        }else broken=true;
                        return;
                    }
                    if(!startup.observe(batch)||recoveryRevision>=0 && batch.revision()!=recoveryRevision){
                        rescan();
                        return;
                    }
                    recoveryRevision=batch.revision();
                    for(var row:batch.rows()){
                        if(++scanned>8192){broken=true;return;}
                        if(!world.equals(row.scope().world())||mode!=row.scope().mode())continue;
                        var old=row.status();
                        if(old.phase()==Phase.FENCED && old.terminal().isEmpty()){
                            if(old.run()==null)privateFences++;
                            else remember(row.scope(),old);
                            if(history.size()>HOT_LIMIT || privateFences>HOT_LIMIT){broken=true;return;}
                        }else if(old.phase()==Phase.RECONCILING && Lifecycle.refused(old)){
                            recovery.add(Lifecycle.refuse(row,true));
                        }else if(old.terminal().isPresent()){
                            if(row.equals(proposed.get(old.run()))){
                                verifiedClosures++;
                                meter.readback.add(old.run());
                            }
                            var terminal=old.terminal().orElseThrow();
                            if(terminal.owner().orElse(null)==Execution){
                                for(var key:terminal.effects().receipts())if(!receipts.add(key)){broken=true;return;}
                            }
                            restore(row,false);
                            if(broken)return;
                        }else{
                            recovery.add(interrupted(row));
                        }
                    }
                }
                long next=results.getLast().cursor();
                if(next>=0){readPage(next);return;}
                pages=null;
                retention.watch(world,mode,history.keySet());
                startup.verified();
                meter.inventory();
                // Consume a verified batch only once. This authorizes settlement
                // of the next rows, never a retry of an unchanged failed write.
                if(!proposed.isEmpty() && verifiedClosures==proposed.size()){
                    proposed.clear();
                    // No old proposal can be matched again after consumption.
                    meter.credited.clear();
                    verifiedClosures=0;
                    startup.writing=false;
                    if(tick>=startup.until)startup.until=tick+RECOVERY_LIMIT;
                }
            }
            // Scan the entire revision before invalidating any cursor. Observe acknowledgements
            // in publication order and keep at most one page of closures on the worker.
            while(!closing.isEmpty() && closing.element().ack().isDone()){
                var pending=closing.remove();
                var ack=pending.ack().join();
                if(!match(pending.row(),ack)||!ack.committed()){rescan();return;}
                meter.confirm(pending.row().status().run());
                meter.remaining--;
                restore(pending.row(),true);
            }
            if(tick>=startup.until && !recovery.isEmpty() && closing.isEmpty()){rescan();return;}
            if(!recovery.isEmpty() && closing.size()<HOT_LIMIT && tick<startup.until){
                Composition.submitRecoveryPage(store,closing.size(),this::enqueueClosures);
                if(broken)return;
            }
            if(recovery.isEmpty() && closing.isEmpty()){
                proposed.clear();
                damaged.values().removeIf(row->!world.equals(row.scope().world()) || mode!=row.scope().mode());
                // A verified return may arrive after readiness. Keep only the
                // outstanding positions already reported on an earlier scan.
                if(recorder==null || damaged.isEmpty())reported=null;
                else{
                    var seen=new HashSet<>(damaged.keySet());
                    seen.retainAll(reported);
                    reported=seen;
                }
                checkAt=tick+READ_RETRY;
                meter.finish();
                available=true;
            }
        }catch(RuntimeException ex){
            if(pages!=null)startup.unreadable=true;
            rescan();
        }
    }
    private void enqueueClosures(){
        while(!recovery.isEmpty() && closing.size()<HOT_LIMIT && tick<startup.until){
            startup.writing=true;
            var row=recovery.remove();
            var prior=proposed.putIfAbsent(row.status().run(),row);
            if(prior!=null && !row.equals(prior) || proposed.size()>8192){
                broken=true;
                return;
            }
            var ack=startup.save(row,row.revision()-1);
            closing.add(new Closing(row,ack.toCompletableFuture()));
        }
    }
    /** Observe only positions that failed the startup inventory. A successful
     * read can authorize settlement, never execution or another start. */
    private void checkRepairs(){
        if(rechecking!=null){
            if(!rechecking.isDone())return;
            var observation=rechecking;
            rechecking=null;
            if(!observation.isCompletedExceptionally()){
                var page=observation.join();
                boolean verified=readable(page) && page.revision()>=recoveryRevision;
                if(verified)
                    for(var row:page.rows())if(checking.remove(row.status().run())!=null)repair(row);
                // An omitted row or loss of the shared publication prevents
                // verification. Preserve the reservation until an exact return.
                // A stale view or queue conflict cannot renew a failed save.
                if(verified || page.state()==ReadState.CORRUPT || page.state()==ReadState.UNAVAILABLE
                        || page.state()==ReadState.UNSUPPORTED_VERSION)
                    for(var id:checking.keySet())repairs.remove(id);
            }
            checking.clear();
        }
        if(damaged.isEmpty() || tick<checkAt)return;
        checkAt=tick+READ_RETRY;
        int count=Math.min(HOT_LIMIT,damaged.size());
        for(int i=0;i<count;i++){
            var next=damaged.pollFirstEntry();
            checking.put(next.getKey(),next.getValue());
            damaged.putLast(next.getKey(),next.getValue());
        }
        rechecking=Composition.recheck(store,checking).toCompletableFuture();
    }
    private void repair(Snapshot row){
        var s=row.status();
        var before=damaged.get(s.run());
        if(before==null || !before.scope().equals(row.scope()))return;
        if(s.terminal().isPresent()){
            // Only a verified readback releases the reservation. An uncertain
            // terminal remains a fence and its receipts remain in use.
            var terminal=s.terminal().orElseThrow();
            if(terminal.owner().orElse(null)==Execution)receipts.addAll(terminal.effects().receipts());
            if(before.status().run()==null)privateFences--;
            else if(Lifecycle.refused(s))history.remove(s.run());
            else restore(row,false);
            damaged.remove(s.run());
            if(damaged.isEmpty())reported=null;
            repairs.remove(s.run());
            return;
        }
        var window=repairs.computeIfAbsent(s.run(),ignored->new RecoveryWindow(tick));
        window.verified();
        if(tick>=window.until){
            if(window.firstExpiry())timeouts.record(TimeoutLimit.NO_PROGRESS,
                TimeoutActivity.DAMAGED_ROW_REPAIR,null,tick,window.until,-1,WorkUnit.CLOSURES,0,1,true);
            return;
        }
        window.writing=true;
        var closed=Lifecycle.refused(s)?Lifecycle.refuse(row,true):interrupted(row);
        // The next observation queues behind the save on the same worker.
        // Neither a lost reply nor an unchanged read can complete the repair.
        window.save(closed,row.revision());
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
        long reading=clock.tick();
        long elapsed=reading-origin;
        if(reading<origin || elapsed<tick || elapsed>Long.MAX_VALUE-1024){
            // Keep the high-water mark and all cutoffs. This turn can revoke but never grant.
            clockFenced=true;
            scheduler.slice(Run::clockFault);
            List.copyOf(learners.values()).forEach(Run::clockFault);
            return;
        }
        if(elapsed==tick)return;
        clockFenced=false;
        tick=elapsed;
        if(!available){observeStartup();return;}
        unresolved.removeIf(Run::settle);
        List.copyOf(learners.values()).forEach(Run::advance);
        scheduler.slice(Run::advance);
        if(!damaged.isEmpty())checkRepairs();
    }
    private Throwable closeFailure;
    public void close(){
        if(Thread.currentThread()!=thread)throw new IllegalStateException();
        if(stopped){
            // Reusing the original throwable can cause self-suppression when
            // try-with-resources follows an explicit close that failed.
            if(closeFailure!=null)throw new IllegalStateException(closeFailure.getMessage(),closeFailure);
            return;
        }
        stopped=true;
        scheduler.slice(Run::shutdownMotion);
        List.copyOf(learners.values()).forEach(Run::shutdownMotion);
        sessions.clear();
        try{store.close();}
        catch(RuntimeException|Error failure){closeFailure=failure;throw failure;}
    }
    private boolean localSession(PrincipalSource who){
        return who!=null && who.host()==host && world.equals(who.world())
            && who.principal()!=null && who.epoch()>=0;
    }
    public void connect(PrincipalSource who){
        confined();
        if(!localSession(who))throw new IllegalArgumentException();
        var current=sessions.get(who.principal());
        if(current==null||current.epoch()<who.epoch())
            sessions.put(who.principal(),new Session(who.epoch(),true));
    }
    public void disconnect(PrincipalSource who){
        confined();
        if(!localSession(who))return;
        // A leave can precede its join. Retire that epoch even if the join was lost.
        var current=sessions.get(who.principal());
        if(current==null||current.epoch()<=who.epoch())
            sessions.put(who.principal(),new Session(who.epoch(),false));
    }
    private boolean valid(PrincipalSource who){
        if(!localSession(who))return false;
        var session=sessions.get(who.principal());
        return session!=null && session.connected() && session.epoch()==who.epoch();
    }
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
            return new Request(List.of(Understanding),new Envelope(envelope.form(),text),"freeText",null);
        }
        String[] parts=raw.split(" ",-1);
        String operation,key="generic";
        Purpose purpose=Action.REQUEST;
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
                require(parts.length>=3);var target=id(parts[1]);
                String label=raw.substring(42);
                require(label.matches("\"[^\"]{1,48}\""));operation="identity";
                purpose=new Naming(target,label.substring(1,label.length()-1));
            }
            case "enroll" -> {require(parts.length==2);purpose=new Enrollment(id(parts[1]));operation="identity";}
            case "citizens" -> {require(parts.length==1);purpose=Action.CITIZENS;operation="identity";}
            case "catalog","inference" -> {
                require(parts.length==1);
                purpose=parts[0].equals("catalog")?Action.CATALOG:Action.INFERENCE;
                operation="catalog";
            }
            default -> throw new IllegalArgumentException();
        }
        var route=switch(operation){
            case "work","organize" -> List.of(Domain,Knowledge,Resolver,Coordination,Execution);
            case "teach","repair" -> List.of(Domain,Knowledge,Resolver,Research,Execution);
            case "address" -> List.of(Understanding,Domain,Knowledge,Resolver,Coordination,Execution);
            case "identity" -> List.of(Domain);
            case "catalog" -> List.of(Domain,Knowledge);
            case "plan" -> List.of(Domain,Knowledge,Resolver,Research,Coordination,Execution);
            case "history","share" -> List.of(Domain,Knowledge,Coordination);
            case "strategy" -> List.of(Understanding,Domain,Knowledge,Resolver,Research,Coordination,Execution);
            default -> throw new IllegalArgumentException();
        };
        var structured=new Intent(Form.COMMAND,operation,key,args,false,purpose);
        // The frozen task contract inspects existing work. Only the original command can initiate repair.
        if ("repair".equals(operation)) {
            var inspect = new Intent(Form.COMMAND, "work", key, args, false);
            return new Request(route, inspect, operation, structured);
        }
        return new Request(route,route.getFirst()==Understanding?envelope:structured,operation,structured);
    }
    private CompletionStage<Submission> reject(PrincipalSource source,Reason why){
        if(recorder!=null)recorder.trace(UUID.randomUUID(),UUID.randomUUID()).rejected(why);
        reply(source,"request rejected: "+why);
        return CompletableFuture.completedFuture(new Rejected(why));
    }
    public CompletionStage<Submission> submit(PrincipalSource source,Envelope input){
        confined();
        if(!valid(source))return reject(source,Reason.AUTHORITY_DENIED);
        if(clockFenced)return reject(source,Reason.BUDGET_EXHAUSTED);
        if(!ready())return reject(source,Reason.STORAGE_UNAVAILABLE);
        Request request;
        if(input==null)return reject(source,Reason.REQUEST_INVALID);
        try{request=parse(input);}catch(IllegalArgumentException|IndexOutOfBoundsException ex){return reject(source,Reason.REQUEST_INVALID);}
        if ("repair".equals(request.operation()) && (host != Host.SERVER || mode != Mode.PRODUCTION
            || !graph.handles(request.input(),store)))
            return reject(source, Reason.AUTHORITY_DENIED);
        if(protectedSlots()>=HOT_LIMIT)return reject(source,Reason.STORAGE_LIMIT_REACHED);
        Run run=new Run(source,request);
        if(!scheduler.admit(source.principal(),run))return reject(source,Reason.BUDGET_EXHAUSTED);
        // The immutable run/trace pair is also the intent ID. No request text goes to disk.
        Phase open=request.route().contains(Execution) && graph.needsIntent()?Phase.PENDING:Phase.ACTIVE;
        try{run.start(open);}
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
                if(raw.startsWith("cancel "))reply(who,cancel(who,key).message());
                else reportStatus(who,key);
            }catch(IllegalArgumentException ex){reply(who,"run unavailable");}
        }else submit(who,input);
        return true;
    }
    private void reportStatus(PrincipalSource who,UUID key){
        var answer=status(who,key);
        // Keep delivery and the one-time live notice independent of this explicit inquiry.
        Optional<String> learning=Optional.empty();
        if(key.equals(answer.run()) && answer.phase()==Phase.CLOSED && store instanceof FileStore files){
            var saved=history.get(key);
            boolean unresolved=activeRun(who,key)!=null || (saved!=null && saved.admissionUnconfirmed());
            learning=files.teachingResult(scope(who,mode),answer).map(result -> switch(result){
                case ADMITTED -> "admitted";
                case QUARANTINED -> "admitted, now quarantined";
                case UNPUBLISHED -> unresolved ? "unconfirmed" : "blocked";
            });
        }
        reply(who,answer.message());
        learning.ifPresent(result -> reply(who,"Skill status for run "+key+" is "+result));
    }
    public Status status(PrincipalSource who,UUID key){
        confined();
        if(ready()&&valid(who)){
            var run = activeRun(who, key);
            if (run != null && run.accepted) return run.current();
            var stored=history.get(key);
            if(stored!=null && stored.scope().equals(scope(who,mode))){
                var answer=retention.current(stored.scope(),stored.status());
                if(answer!=null)return answer.terminal().isPresent()?visible(answer):answer;
            }
        }
        return new Status(null,null,Phase.FENCED,List.of(),0,Optional.empty(),"run unavailable");
    }
    public Status cancel(PrincipalSource who,UUID key){
        confined();
        if(ready()&&valid(who)){
            var run = activeRun(who, key);
            if (run != null && run.phase == Phase.ACTIVE) {
                run.cancel(Reason.CANCELLED);
            }
        }
        return status(who,key);
    }
    private Run activeRun(PrincipalSource who, UUID key) {
        var scheduled = scheduler.find(who.principal());
        if (scheduled != null && scheduled.id.equals(key)) return scheduled;
        var learner = learners.get(key);
        return learner != null && learner.scope.equals(scope(who, mode)) ? learner : null;
    }

    public List<UUID> suggest(PrincipalSource who,boolean cancellable){
        confined();
        if(!ready()||!valid(who))return List.of();
        List<UUID> ids=new ArrayList<>();
        var run=scheduler.find(who.principal());
        if(run!=null&&run.accepted&&(!cancellable||run.phase==Phase.ACTIVE))ids.add(run.id);
        for (var learner : learners.values()) {
            if (ids.size() == 16) break;
            if (learner.scope.equals(scope(who, mode)) && (!cancellable || learner.phase == Phase.ACTIVE)) {
                ids.add(learner.id);
            }
        }
        if(!cancellable)for(var item:history.values()){
            if(ids.size()==16)break;
            if(item.scope().equals(scope(who,mode))&&retained(item))ids.add(item.status().run());
        }
        return List.copyOf(ids);
    }

    static final class AdmissionConfirmation {
        enum Outcome { ADMITTED, BLOCKED, UNCONFIRMED }

        private final long observed;
        private final java.util.function.Predicate<Ack> matches;
        private final long cutoff;
        private final CompletableFuture<Ack> write;
        private final Supplier<CompletionStage<Ack>> verify;
        private CompletableFuture<Ack> readback;
        private long readAfter;

        AdmissionConfirmation(LearnedArtifact.Offer offer, long cutoff,
                              Supplier<CompletionStage<Ack>> publish,
                              Supplier<CompletionStage<Ack>> verify) {
            this(offer.observed(), cutoff, ack -> FileStore.matchesLearnedAdmission(offer, ack), publish, verify);
        }

        AdmissionConfirmation(long observed, long cutoff, java.util.function.Predicate<Ack> matches,
                              Supplier<CompletionStage<Ack>> publish, Supplier<CompletionStage<Ack>> verify) {
            this.observed = observed;
            this.matches = matches;
            this.cutoff = cutoff;
            this.verify = verify;
            write = submit(publish);
            readAfter = observed;
        }

        Optional<Outcome> observe(long now) {
            if (now < observed || now > cutoff) return Optional.of(Outcome.UNCONFIRMED);
            var response = completed(write);
            var read = completed(readback);
            boolean matchingWrite = matches.test(response);
            if ((matchingWrite && response.committed())
                    || (matches.test(read) && read.committed())) {
                return Optional.of(Outcome.ADMITTED);
            }
            if (matchingWrite && (response.state() == WriteState.CONFLICT || response.state() == WriteState.FAILED)) {
                return Optional.of(Outcome.BLOCKED);
            }
            if (now == cutoff) return Optional.of(Outcome.UNCONFIRMED);
            if (now >= readAfter && (readback == null || readback.isDone())
                    && (write.isDone() || now - observed >= READ_RETRY)) {
                readback = submit(verify);
                readAfter = now + READ_RETRY;
            }
            return Optional.empty();
        }

        private static CompletableFuture<Ack> submit(Supplier<CompletionStage<Ack>> task) {
            try {
                return task.get().toCompletableFuture();
            } catch (RuntimeException failure) {
                return CompletableFuture.failedFuture(failure);
            }
        }

        private static Ack completed(CompletableFuture<Ack> future) {
            return future != null && future.isDone() && !future.isCompletedExceptionally()
                ? future.join() : null;
        }
    }

    private final class Run {
        final PrincipalSource source;
        final Scope scope;
        final UUID id=UUID.randomUUID(),trace=UUID.randomUUID();
        final long start=tick,deadline=tick+400;
        private long closingDeadline = deadline;
        private LearningRun learning;
        private NativeRun nativeRun;
        private PendingWork pendingWork;
        private AdmissionConfirmation pendingAdmission;
        private Status admissionDelivery;
        private int handoffs;
        private long lastProgress=-1,lastExpiry=-1;
        private void expired(TimeoutLimit limit,TimeoutActivity activity,long cutoff){
            // One governing limit when local and enclosing cutoffs coincide.
            if(lastExpiry==cutoff)return;
            lastExpiry=cutoff;
            Component owner=switch(activity){
                case COMPONENT_WAIT,CLEANUP_WAIT -> moving!=null || collecting!=null?Execution:waiting==null?null:waiting.owner();
                case DISPATCH -> stages.size()<route.size()?route.get(stages.size()):null;
                default -> null;
            };
            timeouts.record(limit,activity,owner,tick,cutoff,lastProgress,WorkUnit.ROUTE_STAGES,
                handoffs,route.size()-handoffs,activity!=TimeoutActivity.DISPATCH);
        }
        private void publicationExpired(){
            var activity=accepted?TimeoutActivity.CLOSE_WRITE:
                prepared!=null && decision==null?TimeoutActivity.PREPARATION:TimeoutActivity.ADMISSION;
            expired(publication==deadline?TimeoutLimit.HARD_DEADLINE:TimeoutLimit.OPERATION_WAIT,
                activity,publication);
        }
        final List<Component> route;
        final String operation;
        final Intent command;
        final Intent repairIntent;
        Cells.Claim claim;
        BoundedDelivery bounded;
        cc.execution.harvest.Contract.Ticket crop;
        cc.execution.harvest.Contract.Report harvested;
        cc.execution.pickup.Contract.Carrier carrier;
        cc.execution.pickup.Contract.Ticket collecting;
        cc.execution.pickup.Contract.Report picked;
        cc.execution.pickup.Contract pickup;
        Snapshot pickupIntent;
        CompletableFuture<cc.execution.pickup.Contract.Confirmation> pickupAck;
        cc.execution.deposit.Contract.TransferTicket transfer;
        cc.execution.deposit.Contract.TransferReport deposited;
        cc.execution.deposit.Contract.Destination destination;
        cc.execution.deposit.Contract deposit;
        Snapshot depositIntent;
        CompletableFuture<cc.execution.deposit.Contract.TransferConfirmation> depositAck;
        Ticket ticket;
        Contract moving;
        Report report;
        final Composition.Inspection inspection;
        final Recorder.Trace events=recorder==null?null:recorder.trace(id,trace);
        final List<Stage> stages=new ArrayList<>();
        final CompletableFuture<Submission> submission=new CompletableFuture<>();
        final AtomicBoolean withdrawn=retention.withdrawal();
        Phase phase=Phase.PENDING;
        long generation=1,due,publication;
        boolean accepted,refusalPending;
        Object value;
        Snapshot expected,admission,refusal,prepared,offer;
        AdmissionOffer decision;
        CompletableFuture<Ack> repair;
        CompletableFuture<Ack> ack;
        CompletableFuture<ReadResult> reread;
        long readRevision=-1,readBy;
        RecoveryWindow settlement;
        Handle<?> waiting;
        Stage pendingStage;
        Fence fence;
        CleanupToken cleanup;
        Reason stopReason;
        boolean stopIssued;
        Run(PrincipalSource source,Request request){
            this.source=source;scope=scope(source,mode);
            route=request.route();value=request.input();operation=request.operation();
            command=graph.handles(value,store)?(Intent)value:null;
            repairIntent="repair".equals(operation) ? request.structured() : null;
            inspection=mode==Mode.SIMULATION && request.structured()!=null
                ?new Composition.Inspection(id,generation,scope,request.structured()):null;
            if (inspection != null) inspection.begin(value, trace, source.epoch());
        }
        Status current(){
            if (admissionDelivery != null) return visible(admissionDelivery);
            if(phase==Phase.FENCED)return fenced(id,trace,stages,closingDeadline-tick,fence,deposited);
            if (learning != null && phase == Phase.ACTIVE && learning.live != null) {
                long remaining = Math.max(0, learning.live.cutoff() - tick);
                String status = learning.live.preparation().stage() == Learning.Stage.WAIT_FOR_MODEL
                    ? "Learning, waiting for the model" : "Learning, checking the proposed procedure";
                return new Status(id, trace, phase, stages, remaining, Optional.empty(),
                    status + " run " + id + " trace=" + trace + " remaining=" + remaining);
            }
            return transition(id,trace,phase,stages,closingDeadline-tick,null);
        }
        private Ticket reserveMotion(){
            if(command==null || host!=Host.SERVER || mode!=Mode.PRODUCTION || !"teach".equals(operation)
                || !Tasks.parameters(command) || !(store instanceof FileStore files) || !(player instanceof World))
                return null;
            var grant=files.lookup(scope,command).orElse(null);
            if(grant==null || !grant.matches(scope,grant.actor(),command) || uncertainMotion.contains(grant.actor()) ||
                !files.citizens(scope).villagers().equals(List.of(grant.actor())))return null;
            var quantity=command.arguments().get("quantity");
            var candidate=files.policy(grant).flatMap(Cells.Policy::proposal);
            if("2".equals(quantity) && files.supportsTwoCellDelivery(grant) && files.eligible(scope,grant.actor())){
                var program=candidate.filter(Cells.Program::repeatsDelivery).orElseThrow();
                var demand=new DeliveryProgress.Demand(scope,id,trace,source.epoch(),generation,deadline,grant,
                    program.pin(),2);
                bounded=new BoundedDelivery(files,demand);
                crop=demand.firstTicket();
                return null;
            }
            if(!"1".equals(quantity))return null;
            candidate=candidate.filter(p->!p.repeatsDelivery());
            if(candidate.filter(p->p.harvestsSource() || p.collectsSource()).isPresent() && files.eligible(scope,grant.actor())){
                crop=new cc.execution.harvest.Contract.Ticket(scope,id,trace,source.epoch(),generation,deadline,
                    grant,candidate.get().pin());
                return null;
            }
            var program=candidate.filter(Cells.Program::movesSource);
            return program.isEmpty()?null:new Ticket(scope,id,trace,source.epoch(),generation,deadline,
                grant,program.get().pin());
        }
        void start(Phase open){
            ticket=reserveMotion();
            var status=transition(id,trace,ticket==null && crop==null?open:Phase.PENDING,List.of(),400,null);
            if(ticket!=null)status=attach(status,new Report(ticket,Contract.Outcome.ARMED,List.of()));
            if(crop!=null)status=attach(status,new cc.execution.harvest.Contract.Report(crop,
                cc.execution.harvest.Contract.Outcome.ARMED));
            if(!(store instanceof AdmissionStore writer)){
                write(status,0);
                return;
            }
            publication=start+100;
            offer=new Snapshot(scope,source.epoch(),generation,1,status);
            var privateStart=transition(id,trace,Phase.RECONCILING,List.of(),0,null);
            expected=prepared=new Snapshot(scope,source.epoch(),generation,0,privateStart);
            ack=writer.prepare(prepared,withdrawn).toCompletableFuture();
        }
        void write(Status status,long revision){
            if(transfer!=null && revision==1){
                if(deposited==null)deposited=new cc.execution.deposit.Contract.TransferReport(transfer,
                    cc.execution.deposit.Contract.TransferOutcome.UNCERTAIN);
                if(deposited.outcome()==cc.execution.deposit.Contract.TransferOutcome.UNCERTAIN){
                    hold(harvested);
                    holdMotion(transfer.pickup().ticket().origin().ticket().grant().actor());
                    status=Lifecycle.interrupt(depositIntent.status(),false);
                }
                status=attach(status,deposited);
            }else if(collecting!=null && revision==1){
                if(picked==null)picked=new cc.execution.pickup.Contract.Report(collecting,
                    cc.execution.pickup.Contract.Outcome.DENIED);
                if(picked.outcome()==cc.execution.pickup.Contract.Outcome.UNCERTAIN){
                    hold(harvested);
                    status=Lifecycle.interrupt(pickupIntent.status(),false);
                }
                status=attach(status,picked);
            }else if(crop!=null && revision==1){
                if(harvested==null)harvested=new cc.execution.harvest.Contract.Report(crop,
                    cc.execution.harvest.Contract.Outcome.DENIED);
                if(harvested.outcome()==cc.execution.harvest.Contract.Outcome.UNCERTAIN){
                    hold(harvested);
                    status=Lifecycle.interrupt(admission.status(),false);
                }
                status=attach(status,harvested);
            }
            if(ticket!=null && revision==1){
                if(report==null)report=new Report(ticket,Contract.Outcome.DENIED,List.of());
                if(report.outcome()==Contract.Outcome.UNCERTAIN){
                    holdMotion(ticket.grant().actor());
                    status=Lifecycle.interrupt(admission.status(),false);
                }
                status=attach(status,report);
            }
            expected=new Snapshot(scope,source.epoch(),generation,revision+1,status);
            publication=Math.min(tick+100,closingDeadline);
            ack=(status.reply().isPresent()?Composition.settlement(store,expected,revision,null)
                :store.compareAndSet(scope,expected,revision)).toCompletableFuture();
        }
        /** A preparation is never a grant. The second publication shares its deadline. */
        void advanceDecision(){
            if(tick>publication){publicationExpired();fail(Fence.STORAGE);return;}
            if(decision==null && !valid(source)){fail(Fence.STORAGE);return;}
            if(!ack.isDone()){
                if(tick==publication){publicationExpired();fail(Fence.STORAGE);}
                return;
            }
            var answer=ack.join();
            if(!match(expected,answer) || !answer.committed()){fail(Fence.STORAGE);return;}
            if(decision==null){
                if(tick==publication){publicationExpired();fail(Fence.STORAGE);return;}
                // The first preparation can publish an updated legacy inventory.
                // This run already holds a slot. Refuse only an overcommit.
                if(protectedSlots()>HOT_LIMIT){
                    scheduler.release(source.principal(),this);
                    stopDecision(Reason.STORAGE_LIMIT_REACHED);
                    return;
                }
                // This owner turn has validated both the original epoch and the exact
                // preparation. The server now owns resolution even across disconnect.
                lastProgress=tick;
                decision=new AdmissionOffer();
                expected=offer;
                ack=((AdmissionStore)store).accept(offer,decision).toCompletableFuture();
                return;
            }
            admit();
        }
        void admit(){
            reread=null;
            admission=expected;
            lastProgress=tick;
            phase=Phase.ACTIVE;accepted=true;due=tick+delay;
            trimHistory();
            if(events!=null)events.accepted(operation,value instanceof Envelope input?input.form():Form.COMMAND,host);
            submission.complete(new Accepted(id));
            reply(source,"accepted run "+id);
        }
        void stopDecision(Reason reason){
            withdrawn.set(true);
            boolean revoked=decision==null || decision.claim();
            value=null;
            phase=Phase.FENCED;
            due=tick+1;
            settlement=new RecoveryWindow(tick);
            unresolved.add(this);
            if(revoked){
                if(events!=null)events.rejected(reason);
                submission.complete(new Rejected(reason));
                reply(source,"request rejected: "+(reason==Reason.STORAGE_UNAVAILABLE?"storage unavailable":reason));
            }else{
                // The worker won the claim. Only durable evidence can settle this
                // outcome. Never turn a lost response into a definitive refusal.
                submission.completeExceptionally(new TimeoutException("admission unconfirmed"));
                reply(source,"request unconfirmed: check saved requests");
            }
        }
        void finish(Shell shell,Reason reason){
            seal(end(shell,reason,stages));
        }
        void seal(Terminal terminal){
            phase=Phase.CLOSING;
            value=null;
            waiting=null;
            try{write(transition(id,trace,Phase.CLOSED,stages,closingDeadline-tick,terminal),1);}
            catch(RuntimeException ex){fail(Fence.STORAGE);}
        }
        private void stopNavigation(){
            if(moving!=null){
                report=moving.cancel(tick);
                moving=null;
            }
        }
        void shutdownMotion(){
            if (nativeRun != null && phase == Phase.ACTIVE) {
                nativeRun.stop(Reason.INTERRUPTED);
                return;
            }
            pendingWork = null;
            if (learning != null && phase == Phase.ACTIVE) {
                learning.stop(Reason.INTERRUPTED);
                return;
            }
            if(bounded!=null && bounded.started() && phase==Phase.ACTIVE){
                bounded.stop(Reason.INTERRUPTED);
                return;
            }
            if(collecting!=null && phase==Phase.ACTIVE){
                // No dispatch is outstanding between carrier calls. Preserve the observed origin.
                cancel(Reason.INTERRUPTED);
                return;
            }
            if(moving==null)return;
            stopNavigation();
            // Only an orderly shutdown can submit the known prefix. The durable intent
            // still fences this actor if the worker cannot publish it before process loss.
            phase=Phase.CLOSING;
            report=report.uncertain();
            write(Lifecycle.interrupt(admission.status(),false),1);
        }
        void cancel(Reason why){
            if (nativeRun != null && phase == Phase.ACTIVE) {
                nativeRun.stop(why);
                return;
            }
            pendingWork = null;
            if (learning != null && phase == Phase.ACTIVE) {
                learning.stop(why);
                return;
            }
            if(bounded!=null && bounded.started() && phase==Phase.ACTIVE){
                if(events!=null)events.cancelled(why);
                bounded.stop(why);
                return;
            }
            if(moving!=null){
                if(events!=null)events.cancelled(why);
                stopReason=why;
                var outcome=moving.requestStop(tick);
                generation++;
                motionResult(outcome);
                return;
            }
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
        Effects distinct(Effects effects){
            var ids=List.copyOf(new LinkedHashSet<>(effects.receipts()));
            if(stages.getLast().owner()==Execution){
                if((effects.confirmed()>0 && ids.isEmpty()) || ids.stream().anyMatch(Root.this::unavailable))
                    return new Effects(Certainty.UNCERTAIN,0,0,List.of());
                // Reserve on the single host thread. The writer independently checks competing owners.
                receipts.addAll(ids);
            }
            if(ids.size()==effects.receipts().size())return effects;
            return new Effects(effects.certainty(),Math.min(effects.confirmed(),ids.size()),
                effects.remaining(),ids);
        }
        void uncertain(Effects effects){
            var owner=stages.getLast();
            seal(new Terminal(Shell.INTERRUPTED,Optional.empty(),Reason.INTERRUPTED,
                Optional.of(owner.owner()),owner.binding(),effects));
        }
        void lostOutcome(){
            uncertain(new Effects(Certainty.UNCERTAIN,0,0,List.of()));
        }
        void clean(){
            if(tick>cleanup.deadline()){
                expired(TimeoutLimit.CLEANUP,TimeoutActivity.CLEANUP_WAIT,cleanup.deadline());
                lostOutcome();return;
            }
            if(tick<due)return;
            var port=graph.continuation(waiting);
            Step<?> result=stopIssued ? port.pollCleanup(cleanup,waiting) : port.stop(cleanup,waiting);
            stopIssued=true;
            if(result instanceof Waiting<?> pending){
                if(!waiting.equals(pending.handle())){lostOutcome();return;}
                if(tick>=cleanup.deadline()){
                    expired(TimeoutLimit.CLEANUP,TimeoutActivity.CLEANUP_WAIT,cleanup.deadline());
                    lostOutcome();return;
                }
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
            Effects effects=distinct(halt.failure().effects());
            if(effects.certainty()==Certainty.UNCERTAIN){uncertain(effects);return;}
            var shell=stopReason==Reason.CANCELLED?Shell.CANCELLED:Shell.FAILED;
            seal(new Terminal(shell,Optional.empty(),stopReason,Optional.of(waiting.owner()),Binding.SIMULATED,effects));
        }
        void publish(Status status){
            if (nativeRun == null || !nativeRun.canAdmit(status)) {
                publishResult(status, null);
                return;
            }
            long cutoff = Math.min(publication, nativeRun.claim.executionWindow().cutoff());
            if (phase == Phase.FENCED || clockFenced || !valid(source) || tick >= cutoff) {
                publishResult(status, AdmissionConfirmation.Outcome.BLOCKED);
                return;
            }
            pendingAdmission = nativeRun.confirmAdmission(cutoff);
            admissionDelivery = status;
        }
        private void completedAdmission(AdmissionConfirmation.Outcome outcome) {
            var delivery = admissionDelivery;
            pendingAdmission = null;
            admissionDelivery = null;
            publishResult(delivery, outcome);
        }
        private void publishResult(Status status, AdmissionConfirmation.Outcome admission){
            if (nativeRun != null) nativeRun.release();
            if(claim!=null && ((ticket==null && crop==null) || !uncertainMotion.contains(claim.plan().request().key().actor()))){
                graph.leases.release(claim);claim=null;
            }
            if(command!=null && command.purpose() instanceof Enrollment target)
                enrolling.remove(target.villager(),id);
            var result=visible(status);
            boolean notified=phase==Phase.FENCED;
            phase=result.phase();
            scheduler.release(source.principal(),this);
            learners.remove(id, this);
            remember(scope,status,admission==AdmissionConfirmation.Outcome.UNCONFIRMED);
            if(events!=null){
                if(phase==Phase.CLOSED)events.terminal(status.terminal().orElseThrow());
                else if(!notified)events.fenced(Fence.UNCERTAIN);
            }
            reply(source,result.message());
            if (admission != null) {
                var message = switch (admission) {
                    case ADMITTED -> "Skill admitted for run ";
                    case BLOCKED -> "Skill admission blocked for run ";
                    case UNCONFIRMED -> "Skill admission unconfirmed for run ";
                };
                reply(source, message + id);
            }
        }
        void clockFault(){
            if (pendingAdmission != null) {
                completedAdmission(AdmissionConfirmation.Outcome.UNCONFIRMED);
                return;
            }
            if (nativeRun != null && phase == Phase.ACTIVE) {
                nativeRun.stop(Reason.INTERRUPTED);
                return;
            }
            pendingWork = null;
            if (learning != null && phase == Phase.ACTIVE) {
                learning.stop(Reason.INTERRUPTED);
                return;
            }
            if(bounded!=null && bounded.started() && phase==Phase.ACTIVE){
                bounded.holdActor();
                expected=bounded.repairOffer(admission);
                fail(Fence.CLOCK);
                return;
            }
            if(accepted && (phase==Phase.ACTIVE || phase==Phase.CLEANUP)){
                // No closing offer exists yet. A live handle may still have acted.
                var interrupted=Lifecycle.interrupt(current(),true);
                if(waiting!=null){
                    var end=new Terminal(Shell.INTERRUPTED,Optional.empty(),Reason.INTERRUPTED,
                        interrupted.terminal().orElseThrow().owner(),interrupted.terminal().orElseThrow().binding(),
                        new Effects(Certainty.UNCERTAIN,0,0,List.of()));
                    interrupted=transition(id,trace,Phase.CLOSED,stages,0,end);
                }
                if(depositIntent!=null){
                    interrupted=Lifecycle.interrupt(depositIntent.status(),false);
                    holdMotion(crop.grant().actor());
                    hold(harvested);
                }else if(collecting!=null){
                    interrupted=Lifecycle.interrupt(pickupIntent.status(),false);
                    hold(harvested);
                }else if(crop!=null){
                    interrupted=Lifecycle.interrupt(admission.status(),harvested==null);
                    if(harvested!=null){
                        harvested=new cc.execution.harvest.Contract.Report(crop,
                            cc.execution.harvest.Contract.Outcome.UNCERTAIN,harvested.change());
                        hold(harvested);
                        interrupted=attach(interrupted,harvested);
                    }
                }
                if(ticket!=null){
                    stopNavigation();
                    interrupted=Lifecycle.interrupt(admission.status(),report==null);
                    if(report!=null){
                        holdMotion(ticket.grant().actor());
                        interrupted=attach(interrupted,report.uncertain());
                    }
                }
                expected=new Snapshot(scope,source.epoch()+1,++generation,2,interrupted);
                value=null;
            }
            // A submitted close remains authoritative. Reconcile it before any retry.
            fail(Fence.CLOCK);
        }
        void fail(Fence cause){
            if(phase==Phase.FENCED)return;
            scheduler.release(source.principal(),this);
            learners.remove(id, this);
            if (learning != null) learning.release();
            if (nativeRun != null) nativeRun.release();
            pendingWork = null;
            if(!accepted){
                if(prepared!=null){stopDecision(Reason.STORAGE_UNAVAILABLE);return;}
                // Withdraw a queued opening. Only readback can settle a write already underway.
                withdrawn.set(true);
                if(events!=null)events.rejected(Reason.STORAGE_UNAVAILABLE);
                // Rejection is final. A possibly committed start still needs a private,
                // bounded settlement slot. It must never enter the route or publish an ID.
                if(expected!=null){
                    admission=expected;
                    phase=Phase.FENCED;
                    due=Math.max(due,tick+1);
                    settlement=new RecoveryWindow(tick);
                    unresolved.add(this);
                }
                var rejected=new Rejected(Reason.STORAGE_UNAVAILABLE);
                var answer=ack==null || ack.isCompletedExceptionally()?null:ack.getNow(null);
                if(repair!=null){
                    // The last admission turn already offered private interruption.
                    // A late start response cannot authorize a second publication.
                    expected=Lifecycle.refuse(admission,true);
                    settlement.writing=true;
                    due=tick+READ_RETRY;
                    submission.complete(rejected);
                }else if(answer!=null && match(admission,answer) && answer.committed()){
                    // A failed marker write is not proof of refusal. The owner can
                    // still reconcile this opening before the original cutoff.
                    var marker=Lifecycle.refuse(admission,false);
                    refusal=marker;
                    boolean waitForProof=cause==Fence.STORAGE && tick<publication;
                    try{
                        store.compareAndSet(scope,marker,admission.revision()).whenComplete((result,error)->{
                            if(!waitForProof || (match(marker,result) && result.committed()))
                                submission.complete(rejected);
                        });
                    }catch(RuntimeException ex){if(!waitForProof)submission.complete(rejected);}
                    if(waitForProof){refusalPending=true;return;}
                    // A late start cannot borrow time from private settlement.
                    if(tick>=publication)submission.complete(rejected);
                }else if(cause==Fence.STORAGE && tick<publication &&
                        (answer==null || !match(admission,answer) || answer.state()==WriteState.UNCERTAIN)){
                    // The write may have landed. Use the remaining admission time to
                    // read the exact intent and record its interruption before replying.
                    refusalPending=true;
                    scan();
                    return;
                }else submission.complete(rejected);
                reply(source,"request rejected: storage unavailable");
                return;
            }
            // Release the scheduler, but keep the history reservation while durability is unknown.
            if(cause==Fence.STORAGE||cause==Fence.UNAVAILABLE||cause==Fence.CLOCK){
                due=cause==Fence.CLOCK?tick+1:closingDeadline;
                settlement=new RecoveryWindow(due);
                unresolved.add(this);
            }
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
        void checkExpiringStart(){
            // One scoped observation while the final acknowledgement is still eligible.
            if(tick==publication-1){
                scan();
                due=tick+READ_RETRY;
            }
            if(tick!=publication || reread==null || !reread.isDone())return;
            var proof=reread.isCompletedExceptionally()?null:reread.getNow(null);
            reread=null;
            // This turn saw no reply. Only a publication newer than the startup
            // inventory and matching the whole opening can retire this intent.
            if(proof==null || !readable(proof) || proof.state()!=ReadState.FOUND ||
                    proof.revision()<=recoveryRevision || !proof.rows().contains(expected))return;
            var close=Lifecycle.refuse(expected,true);
            try{repair=store.compareAndSet(scope,close,expected.revision()).toCompletableFuture();}
            catch(RuntimeException failure){repair=CompletableFuture.failedFuture(failure);}
        }
        boolean startResolvedBeforeRead;
        void scan(){
            startResolvedBeforeRead=ack==null || ack.isDone();
            readRevision=-1;
            reread=read(0);
        }
        CompletableFuture<ReadResult> read(long cursor){
            readBy=Math.max(closingDeadline+READ_RETRY,tick+100);
            try{return Composition.readSettlement(store,scope,id,cursor).toCompletableFuture();}
            catch(RuntimeException ex){return CompletableFuture.failedFuture(ex);}
        }
        /** Reads the stored row back after an uncertain write. True once a read has determined it. */
        boolean readBack(){
            if(reread==null){
                if(tick>=due)scan();
                return false;
            }
            if(!reread.isDone()){
                // An orphaned read has no side effects. Leave room for its late response
                // through the foreground deadline, then obtain a new authoritative view.
                if(phase==Phase.FENCED && tick>=readBy){
                    if(readBy!=settlement.until)
                        expired(TimeoutLimit.OPERATION_WAIT,TimeoutActivity.SETTLEMENT_READ,readBy);
                    reread=null;due=tick+READ_RETRY;
                }
                return false;
            }
            var batch=reread.isCompletedExceptionally()?null:reread.join();
            reread=null;
            if(settlement==null ? batch==null || !readable(batch) : !settlement.observe(batch)){
                due=tick+READ_RETRY;
                return false;
            }
            // The rows changed under the scan: start it again.
            if(readRevision>=0&&readRevision!=batch.revision()){due=tick+READ_RETRY;return false;}
            readRevision=batch.revision();
            for(var snap:batch.rows()){
                if(snap.scope().equals(scope)&&snap.status().run().equals(id)){
                    if(!accepted && prepared!=null){
                        due=tick+READ_RETRY;
                        if(snap.equals(expected) && snap.status().terminal().isPresent()){
                            restore(snap,true);
                            return true;
                        }
                        if(!snap.equals(prepared) && !snap.equals(offer) || !canRetry())return false;
                        // No route can have started here. Settle only the version
                        // actually found, under its original scope and trace.
                        expected=snap.equals(prepared)?Lifecycle.refuse(snap,true):
                            new Snapshot(scope,snap.epoch()+1,snap.generation()+1,2,
                                Lifecycle.interrupt(snap.status(),true));
                        repair=settlement.save(expected,snap.revision()).toCompletableFuture();
                        return false;
                    }
                    if(!accepted){
                        due=tick+READ_RETRY;
                        if(!snap.equals(admission) && !snap.equals(refusal))
                            return snap.equals(expected) && snap.status().terminal().isPresent();
                        if(!canRetry())return false;
                        var close=Lifecycle.refuse(snap,true);
                        expected=close;
                        repair=settlement.save(close,snap.revision()).toCompletableFuture();
                        if(refusalPending)repair.thenAccept(result->{
                            if(match(close,result) && result.committed())
                                submission.complete(new Rejected(Reason.STORAGE_UNAVAILABLE));
                        });
                        return false;
                    }
                    if(snap.equals(expected) && snap.status().terminal().isPresent()){
                        publish(snap.status());return true;
                    }
                    if(phase!=Phase.FENCED){fail(Fence.STORAGE);return true;}
                    if(bounded!=null && bounded.started()){
                        if(bounded.sameOpening(snap) && canRetry()){
                            expected=bounded.repairOffer(snap);
                            repair=settlement.save(expected,1).toCompletableFuture();
                        }
                        due=tick+READ_RETRY;
                        return false;
                    }
                    // Reissue only the exact proposed close, and only over our own committed start.
                    // Never redispatch the route or grant a fresh execution budget.
                    if(depositIntent!=null && snap.equals(pickupIntent) && canRetry()){
                        // Only the earlier pickup intent is durable. Keep its native origin fenced on settlement.
                        hold(harvested);
                        var interrupted=Lifecycle.interrupt(pickupIntent.status(),false);
                        expected=new Snapshot(scope,expected.epoch(),expected.generation(),2,interrupted);
                        repair=settlement.save(expected,1).toCompletableFuture();
                    }else if(pickupIntent!=null && snap.equals(admission) && canRetry()){
                        // The worker never stored the dependent intent. Keep the known origin fenced.
                        var lost=new cc.execution.harvest.Contract.Report(crop,
                            cc.execution.harvest.Contract.Outcome.UNCERTAIN,harvested.change());
                        hold(lost);
                        var interrupted=attach(Lifecycle.interrupt(admission.status(),false),lost);
                        expected=new Snapshot(scope,expected.epoch(),expected.generation(),2,interrupted);
                        repair=settlement.save(expected,1).toCompletableFuture();
                    }else if(snap.equals(depositIntent!=null?depositIntent:
                            pickupIntent==null?admission:pickupIntent) && canRetry())
                        repair=settlement.save(expected,admission.revision()).toCompletableFuture();
                    due=tick+READ_RETRY;
                    return false;
                }
            }
            if(batch.cursor()<0){
                // A timed-out asynchronous write may still land after this negative read.
                if(!accepted && startResolvedBeforeRead)return true;
                if(phase!=Phase.FENCED){fail(Fence.STORAGE);return true;}
                due=tick+READ_RETRY;
                return false;
            }
            reread=read(batch.cursor());
            return false;
        }
        boolean canRetry(){
            settlement.verified();
            if(tick>=settlement.until)return false;
            settlement.writing=true;
            return true;
        }
        boolean settle(){
            boolean writing=repair!=null;
            boolean done=settleWrite();
            if(!done && settlement.firstExpiry())
                expired(TimeoutLimit.NO_PROGRESS,writing?TimeoutActivity.SETTLEMENT_WRITE:
                    TimeoutActivity.SETTLEMENT_READ,settlement.until);
            if(!accepted && !submission.isDone() && (done || tick>=publication)){
                if(!done && tick>=publication)
                    expired(TimeoutLimit.OPERATION_WAIT,TimeoutActivity.ADMISSION_READBACK,publication);
                submission.complete(new Rejected(Reason.STORAGE_UNAVAILABLE));
            }
            if(refusalPending && submission.isDone()){
                refusalPending=false;
                reply(source,"request rejected: storage unavailable");
            }
            return done;
        }
        boolean settleWrite(){
            try{
                if(repair==null)return readBack();
                if(!repair.isDone() && tick<due)return false;
                var sent=repair;
                repair=null;
                if(sent.isDone()){
                    var result=sent.join();
                    if(match(expected,result)&&result.committed()){
                        if(accepted)publish(expected.status());
                        else if(prepared!=null)restore(expected,true);
                        return true;
                    }
                }
            }catch(RuntimeException ex){reread=null;}
            due=tick+READ_RETRY;
            return false;
        }
        // Domain authorizes a read, never an assignment. No observation survives its host turn.
        Object inspect(Context context,Scoped subject){
            if(subject.reply().isPresent()){
                var reply=subject.reply().get();
                if(subject.actor()!=null || reply.answer()!=Answer.TASK_DENIED && reply.answer()!=Answer.TASK_INVALID)
                    throw new IllegalStateException("task rejection");
                return reply;
            }
            if(host!=Host.SERVER || subject.actor()==null || !(player instanceof World nativeWorld)
                    || !(store instanceof Tasks.Directory directory) || !(store instanceof Membership roster))
                return new CommandReply(Answer.TASK_DENIED);
            var grant=directory.lookup(scope,command).orElseThrow();
            if(!grant.matches(scope,subject.actor(),command) ||
                    !roster.citizens(scope).villagers().equals(List.of(subject.actor())))
                return new CommandReply(Answer.TASK_DENIED);
            var query=new Tasks.Read(context,source,command,grant);
            if(store instanceof cc.adapter.FileStore files){
                var policy=files.policy(grant);
                if(policy.isPresent()){
                    var configured=policy.get().proposal();
                    boolean admissible=configured.map(program->program.acceptsQuantity(query)).orElse(query.quantity()==1);
                    if(!admissible)return new CommandReply(Answer.TASK_INVALID);
                    return new Lookup.Request(query,stages.getFirst());
                }
            }
            var observation=nativeWorld.observe(query);
            if(observation.request()!=query || !valid(source) || context.tick()!=tick ||
                    context.generation()!=generation || !id.equals(context.run()))
                throw new IllegalStateException("stale task read");
            if(observation instanceof Tasks.Blocked blocked)
                return new CommandReply(switch(blocked.blocker()){
                    case ACCESS -> Answer.TASK_DENIED;
                    case ACTOR -> Answer.TASK_ACTOR;
                    case REACH -> Answer.TASK_REACH;
                    case TARGET -> Answer.TASK_TARGET;
                });
            var facts=(Tasks.Facts)observation;
            if(facts.mature()<query.quantity())return new CommandReply(Answer.TASK_SUPPLY);
            if(facts.space()<query.quantity())return new CommandReply(Answer.TASK_SPACE);
            if(facts.carrying()<1)return new CommandReply(Answer.TASK_CARRY);
            return new Lookup.Request(query,stages.getFirst());
        }
        void forward(Object next){
            handoffs++;lastProgress=tick;
            value=next;
            due=tick+delay;
        }
        Lookup.Input current(Context context,Lookup.View view){
            var request=view.request();
            var original=request.authorized();
            var catalog=((cc.adapter.FileStore)store).learnedCatalog();
            if(!catalog.authorized(request) || view.fault()==Reason.AUTHORITY_DENIED)
                return new Lookup.Input(view,stages.getLast(),view.revision(),false,graph.support(),Optional.empty());
            long revision=catalog.revision(request);
            if(view.fault()!=Reason.NONE || revision!=view.revision())
                return new Lookup.Input(view,stages.getLast(),revision,true,graph.support(),Optional.empty());
            // Renew the Domain read in its original scope. The enclosing resolver
            // retains the actual third sequence and Knowledge output link.
            var first=original.context();
            var fresh=new Context(scope,source.epoch(),id,generation,deadline,context.budget(),
                first.sequence(),first.predecessor(),tick,false);
            var query=new Tasks.Read(fresh,source,command,original.grant());
            var files = (FileStore) store;
            var policy = files.policy(query.grant());
            if(policy.isPresent()){
                var configured=policy.get();
                var support=Lookup.Support.DIRECT;
                if(configured.proposal().filter(Cells.Program::repeatsDelivery).isPresent())
                    support=bounded!=null && bounded.demand.grant().equals(query.grant()) && query.quantity()==2 &&
                        bounded.files.supportsTwoCellDelivery(query.grant())?Lookup.Support.DIRECT:Lookup.Support.ABSENT;
                return new Lookup.Input(view,stages.getLast(),catalog.revision(request),true,support,
                    Optional.of(new Tasks.Clearance(query,configured)));
            }
            var observation=((World)player).observe(query);
            if(observation.request()!=query || !valid(source) || context.tick()!=tick ||
                !catalog.authorized(request))throw new IllegalStateException("stale renewed observation");
            var support = permitsLearning(files, query.grant()) ? Lookup.Support.DIRECT : graph.support();
            return new Lookup.Input(view, stages.getLast(), catalog.revision(request), true, support, Optional.of(observation));
        }
        CommandReply resolved(Lookup.Decision decision){
            return new CommandReply(switch(decision.route()){
                case RESOLVED -> Answer.LOOKUP_KNOWN;
                case MISSING_IMPLEMENTATION -> Answer.LOOKUP_MISSING;
                case INCOMPATIBLE -> Answer.LOOKUP_INCOMPATIBLE;
                case UNAUTHORIZED -> Answer.LOOKUP_DENIED;
                case UNSUPPORTED_RUNTIME -> Answer.LOOKUP_UNSUPPORTED;
                case NEEDS_PLANNING -> Answer.LOOKUP_PLANNING;
                case BLOCKED -> switch(decision.reason()){
                    case STORAGE_UNAVAILABLE -> Answer.LOOKUP_UNAVAILABLE;
                    case ARTIFACT_INVALID -> Answer.LOOKUP_INVALID;
                    case ARTIFACT_QUARANTINED -> Answer.LOOKUP_QUARANTINED;
                    case STALE_OBSERVATION -> Answer.LOOKUP_STALE;
                    case ACTOR_UNAVAILABLE -> Answer.LOOKUP_ACTOR;
                    case TARGET_UNAVAILABLE -> Answer.LOOKUP_TARGET;
                    case TARGET_INVALID -> Answer.LOOKUP_REACH;
                    case RESOURCE_MISSING -> Answer.LOOKUP_SUPPLY;
                    case STORAGE_LIMIT_REACHED -> decision.input().observation().orElseThrow()
                        instanceof Tasks.Facts facts && facts.space()<facts.request().quantity()
                        ? Answer.LOOKUP_SPACE:Answer.LOOKUP_CARRY;
                    default -> Answer.LOOKUP_BLOCKED;
                };
            });
        }
        private boolean permitsLearning(FileStore files, Tasks.Grant grant) {
            return files.permitsLearning(grant) && player instanceof Learning.NativeWorld nativeWorld
                && nativeWorld.supportsDelivery(grant);
        }

        private boolean startLearning(Lookup.Decision decision, Optional<Learning.Repair> origin) {
            if (model == null || start > Long.MAX_VALUE - 24_400 || admission == null || !accepted) return false;
            var slot = model.reserve(id).orElse(null);
            if (slot == null) return false;
            try {
                learning = new LearningRun((FileStore) store, decision.input().view(), model, slot, origin);
                learning.prepare(Learning.Stage.WAIT_FOR_MODEL, stages.getLast().output(), deadline - 121);
                return true;
            } catch (RuntimeException failure) {
                model.release(slot);
                learning = null;
                throw failure;
            }
        }

        private boolean startWork(Lookup.Decision decision) {
            if (!(player instanceof World world) || !(player instanceof Learned.NativeWorld nativeWorld)
                || !accepted || admission == null || tick >= deadline - Learning.SETTLEMENT_RESERVE) {
                return false;
            }
            var input = decision.input();
            var lookup = input.view();
            var files = (FileStore) store;
            var catalog = files.learnedCatalog();
            var request = lookup.request().authorized();
            var artifact = catalog.learned(lookup.request()).orElse(null);
            var selected = decision.selected().orElseThrow();
            if (artifact == null || !selected.admission().equals(artifact.firstTrial())
                || !selected.pin().equals(artifact.pin()) || catalog.revision(lookup.request()) != lookup.revision()) {
                return false;
            }
            var identity = new LearnedExecution.Request(scope, id, trace, source.epoch(), generation, 1,
                request.grant(), request.quantity());
            var bounds = new LearnedExecution.Window(identity, start, deadline, Optional.empty());
            var work = new LearnedWork(bounds, UUID.randomUUID(), stages.getLast().output(), tick,
                Learning.digest(artifact.body().program().getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                selected.pin(), selected.admission(), lookup.revision());
            pendingWork = new PendingWork(files, lookup, work, artifact, world, nativeWorld);
            return true;
        }

        private final class PendingWork {
            private final FileStore files;
            private final Lookup.View lookup;
            private final LearnedWork work;
            private final LearnedArtifact artifact;
            private final World world;
            private final Learned.NativeWorld nativeWorld;
            private record Review(cc.research.generationrequest.Contract.Evaluation result, OptionalInt shortfall) {}
            private final CompletableFuture<Review> validated;
            private AdmissionConfirmation confirmation;

            PendingWork(FileStore files, Lookup.View lookup, LearnedWork work, LearnedArtifact artifact,
                        World world, Learned.NativeWorld nativeWorld) {
                this.files = files;
                this.lookup = lookup;
                this.work = work;
                this.artifact = artifact;
                this.world = world;
                this.nativeWorld = nativeWorld;
                validated = CompletableFuture.supplyAsync(() -> {
                    int demand = work.request().quantity();
                    var result = new cc.research.generationrequest.Real().check(artifact.body().program(), demand);
                    var shortfall = result instanceof cc.research.generationrequest.Contract.Failure
                        ? new cc.research.admissiondecision.Real().shortfall(artifact, demand) : OptionalInt.empty();
                    return new Review(result, shortfall);
                });
            }

            private boolean current() {
                var catalog = files.learnedCatalog();
                var grant = work.request().grant();
                return pendingWork == this && phase == Phase.ACTIVE && accepted && valid(source)
                    && generation == work.request().generation() && tick < work.workEnd()
                    && (!uncertainMotion.contains(grant.actor()) || settledTransfers.containsKey(grant.actor()))
                    && files.eligible(scope, grant.actor()) && catalog.authorized(lookup.request())
                    && permitsLearning(files, grant)
                    && catalog.revision(lookup.request()) == lookup.revision()
                    && catalog.learned(lookup.request()).filter(artifact::equals).filter(work::binds).isPresent();
            }

            private boolean reconciled(UUID prior) {
                var grant = work.request().grant();
                var first = lookup.request().authorized().context();
                var fresh = new Context(scope, source.epoch(), id, generation, deadline, first.budget(),
                    first.sequence(), first.predecessor(), tick, false);
                var read = new Tasks.Read(fresh, source, command, grant);
                var observed = nativeWorld.afterTransfer(read, work.pin(), this::current);
                return pendingWork == this && current() && fresh.tick() == tick
                    && prior.equals(settledTransfers.get(grant.actor()))
                    && files.matchesBoundary(prior, work, tick, observed.orElse(null));
            }

            private void closeWith(Answer answer) {
                pendingWork = null;
                phase = Phase.CLOSING;
                value = null;
                write(Lifecycle.command(id, trace, stages, deadline - tick, new CommandReply(answer)), 1);
            }

            private void checkDefect(int ceiling) {
                // The resolver's earlier reading cannot establish availability after async validation.
                var first = lookup.request().authorized().context();
                var fresh = new Context(scope, source.epoch(), id, generation, deadline, first.budget(),
                    first.sequence(), first.predecessor(), tick, false);
                var query = new Tasks.Read(fresh, source, command, work.request().grant());
                var observed = world.observe(query);
                if (pendingWork != this) return; // a cancellation during the native read won
                if (!current() || observed.request() != query || fresh.tick() != tick) {
                    closeWith(Answer.LOOKUP_STALE);
                    return;
                }
                if (observed instanceof Tasks.Blocked blocked) {
                    closeWith(switch (blocked.blocker()) {
                        case ACCESS -> Answer.LOOKUP_DENIED;
                        case ACTOR -> Answer.LOOKUP_ACTOR;
                        case REACH -> Answer.LOOKUP_REACH;
                        case TARGET -> Answer.LOOKUP_TARGET;
                    });
                    return;
                }
                if (!(observed instanceof Tasks.Facts facts)) { closeWith(Answer.LOOKUP_STALE); return; }
                if (facts.mature() < query.quantity()) { closeWith(Answer.LOOKUP_SUPPLY); return; }
                if (facts.space() < query.quantity()) { closeWith(Answer.LOOKUP_SPACE); return; }
                if (facts.carrying() < 1) { closeWith(Answer.LOOKUP_CARRY); return; }
                var defect = new LearnedArtifact.Defect(work, artifact.checkedProof(), tick, facts.revision(),
                    facts.mature(), facts.space(), facts.carrying(), ceiling);
                confirmation = new AdmissionConfirmation(tick, work.workEnd(),
                    ack -> FileStore.matchesLearnedDefect(defect, ack) && (!ack.committed()
                        || files.learnedCatalog().defect(lookup.request()).filter(defect::equals).isPresent()),
                    () -> files.learnedDefect(defect, false), () -> files.learnedDefect(defect, true));
            }

            void advance() {
                if (confirmation != null) {
                    confirmation.observe(tick).ifPresent(result -> closeWith(
                        result == AdmissionConfirmation.Outcome.ADMITTED ? Answer.LOOKUP_QUARANTINED
                            : Answer.LOOKUP_UNAVAILABLE));
                    return;
                }
                if (tick >= work.workEnd()) {
                    cancel(Reason.BUDGET_EXHAUSTED);
                    return;
                }
                if (!validated.isDone()) return;
                if (!current()) { closeWith(Answer.LOOKUP_STALE); return; }
                var review = validated.join();
                var actor = work.request().grant().actor();
                var prior = settledTransfers.get(actor);
                if (prior != null && (review.shortfall().isPresent() || !reconciled(prior))) {
                    if (pendingWork == this) closeWith(Answer.LOOKUP_STALE);
                    return;
                }
                if (review.shortfall().isPresent()) {
                    checkDefect(review.shortfall().getAsInt());
                    return;
                }
                if (!(review.result() instanceof cc.research.generationrequest.Contract.Candidate candidate)
                    || !artifact.supports(candidate)) {
                    closeWith(Answer.LOOKUP_INCOMPATIBLE);
                    return;
                }
                pendingWork = null;
                if (!graph.learnedLeases.claim(work)) {
                    phase = Phase.CLOSING;
                    value = null;
                    write(Lifecycle.command(id, trace, stages, deadline - tick, new CommandReply(Answer.CELL_REFUSED)), 1);
                    return;
                }
                try {
                    nativeRun = new NativeRun(files, lookup, world, nativeWorld, work, candidate);
                    if (prior != null && settledTransfers.remove(actor, prior)) uncertainMotion.remove(actor);
                } catch (RuntimeException failure) {
                    graph.learnedLeases.release(work);
                    throw failure;
                }
            }
        }

        private final class LearningRun {
            private final FileStore files;
            private final Lookup.View lookup;
            private final LocalModel model;
            private final LocalModel.Slot slot;
            private final Learning.Attempt attempt;
            private final Format format;
            private final cc.research.generationrequest.Real generationRequest =
                new cc.research.generationrequest.Real();
            private Learning.Preparation prepared;
            private Learning.Activation offered, live;
            private Learning.Call call;
            private LearningStep step;
            private CompletableFuture<Ack> saving, readback;
            private CompletableFuture<ModelAnswer> response;
            private ModelAnswer answered;
            private Learning.Result result;
            private int inputBytes, outputBytes;
            private long started;
            private UUID lastProof;
            private byte[] packet;
            private boolean released;

            private final CompletableFuture<cc.research.generationrequest.Contract.Evaluation> priorCheck;

            LearningRun(FileStore files, Lookup.View lookup, LocalModel model, LocalModel.Slot slot,
                        Optional<Learning.Repair> origin) {
                this.files = files;
                this.lookup = lookup;
                this.model = model;
                this.slot = slot;
                var request = lookup.request().authorized();
                var limits = new Learning.Limits(start, 12_000, 12_000, 400, start + 24_400);
                attempt = new Learning.Attempt(scope, id, trace, source.epoch(), generation, admission.revision(),
                    request.grant(), request.quantity(), limits, origin);
                format = files.learningFormat(attempt.grant()).orElseThrow();
                inputBytes = attempt.initial().inputBytes();
                outputBytes = attempt.initial().outputBytes();
                priorCheck = origin.map(link -> {
                    var original = files.catalog().read(lookup.request()).roots().getFirst();
                    if (!original.quarantined() || !original.hash().equals(link.pin())
                        || !original.decision().equals(link.admission())) throw new IllegalStateException("stale predecessor");
                    return CompletableFuture.supplyAsync(() ->
                        generationRequest.check(original.body().program(), attempt.quantity(), format));
                }).orElse(null);
            }

            void prepare(Learning.Stage stage, UUID proof, long cutoff) {
                var charges = stage == Learning.Stage.DELIVER ? result.charges() : attempt.initial();
                prepared = new Learning.Preparation(attempt, stage, proof, tick, cutoff, charges);
                beginSave(LearningStep.PREPARING, files.prepareLearning(prepared));
            }

            private void beginSave(LearningStep next, CompletionStage<Ack> work) {
                started = tick;
                step = next;
                saving = work.toCompletableFuture();
                readback = null;
            }

            private Reason prerequisite() {
                var catalog = files.learnedCatalog();
                if (released || !valid(source) || generation != attempt.generation()
                    || !permitsLearning(files, attempt.grant()) || !files.eligible(scope, attempt.grant().actor())
                    || files.learningFormat(attempt.grant()).filter(format::equals).isEmpty()
                    || format != Format.SEQUENTIAL && !files.permitsLearningTrial(attempt.request(), format)
                    || !catalog.authorized(lookup.request())) return Reason.AUTHORITY_DENIED;
                if (attempt.repair().isPresent() && (!attempt.repair().equals(files.repairFor(lookup.request(), id, repairIntent))
                    || uncertainMotion.contains(attempt.grant().actor()) || settledTransfers.containsKey(attempt.grant().actor())))
                    return Reason.AUTHORITY_DENIED;
                return catalog.revision(lookup.request()) == lookup.revision() && catalog.learned(lookup.request()).isEmpty()
                    ? Reason.NONE : Reason.STALE_OBSERVATION;
            }

            void advance() {
                if (nativeRun != null) {
                    nativeRun.advance();
                    return;
                }
                var blocker = prerequisite();
                if (blocker != Reason.NONE) {
                    stop(blocker);
                    return;
                }
                long cutoff = switch (step) {
                    case PREPARING -> prepared.previousCutoff();
                    case ACTIVATING -> offered.cutoff();
                    case QUEUED, CALL_INTENT, RESPONSE, RESULT -> live.cutoff();
                };
                if (tick > cutoff) {
                    expired(TimeoutLimit.EXECUTION_WINDOW, TimeoutActivity.COMPONENT_WAIT, cutoff);
                    stop(Reason.BUDGET_EXHAUSTED);
                    return;
                }
                switch (step) {
                    case PREPARING -> {
                        var confirmed = confirmation(prepared.position());
                        if (confirmed == null) return;
                        if (prepared.stage() == Learning.Stage.LEARN && !model.holds(slot)) {
                            stop(Reason.MODEL_UNAVAILABLE);
                            return;
                        }
                        lastProof = prepared.proof();
                        offered = prepared.confirm(confirmed, tick).orElse(null);
                        if (offered == null) {
                            stop(Reason.BUDGET_EXHAUSTED);
                            return;
                        }
                        closingDeadline = attempt.limits().hardDeadline();
                        beginSave(LearningStep.ACTIVATING, files.activateLearning(offered));
                    }
                    case ACTIVATING -> {
                        var confirmed = confirmation(offered.position());
                        if (confirmed == null) return;
                        if (tick >= offered.cutoff()) {
                            stop(Reason.BUDGET_EXHAUSTED);
                            return;
                        }
                        live = offered;
                        if (live.preparation().stage() == Learning.Stage.WAIT_FOR_MODEL) {
                            step = LearningStep.QUEUED;
                            scheduler.release(source.principal(), Run.this);
                            learners.put(id, Run.this);
                            reply(source, currentStatus());
                        } else if (live.preparation().stage() == Learning.Stage.DELIVER) {
                            beginTrial(confirmed);
                        } else if (priorCheck != null) {
                            if (priorCheck.isCompletedExceptionally()
                                || !(priorCheck.join() instanceof cc.research.generationrequest.Contract.Failure rejected)
                                || !repairReady()) { stop(Reason.STALE_OBSERVATION); return; }
                            dispatchIntent(Optional.of(rejected), attempt.repair().map(Learning.Repair::prior));
                        } else dispatchIntent(Optional.empty(), Optional.empty());
                    }
                    case QUEUED -> {
                        if (model.holds(slot) && (priorCheck == null || priorCheck.isDone()))
                            prepare(Learning.Stage.LEARN, slot.proof(), live.cutoff());
                    }
                    case CALL_INTENT -> {
                        var confirmed = confirmation(call.position());
                        if (confirmed == null) return;
                        lastProof = call.id();
                        if (priorCheck != null && !repairReady()) { stop(Reason.STALE_OBSERVATION); return; }
                        response = model.generate(slot, call, confirmed, tick, packet,
                            () -> attempt.repair().isEmpty() || files.currentRepairPermission(attempt)).thenApplyAsync(answer -> {
                            var evaluation = answer.state() == LocalModel.State.ANSWERED
                                ? generationRequest.check(answer.content(), attempt.quantity(), format) : null;
                            return new ModelAnswer(answer, evaluation);
                        });
                        inputBytes += packet.length;
                        packet = null;
                        step = LearningStep.RESPONSE;
                    }
                    case RESPONSE -> receiveAnswer();
                    case RESULT -> {
                        if (confirmation(result.position()) != null) {
                            lastProof = result.proof();
                            useResult();
                        }
                    }
                }
            }

            private String currentStatus() { return Run.this.current().message(); }

            private Ack confirmation(long position) {
                if (saving.isDone() && !saving.isCompletedExceptionally()) {
                    var answer = saving.join();
                    if (attempt.matches(answer, position)) return answer;
                }
                if (readback == null && (saving.isDone() || tick >= started + READ_RETRY)) {
                    var read = switch (step) {
                        case PREPARING -> files.readLearning(prepared);
                        case ACTIVATING -> files.readLearning(offered);
                        case CALL_INTENT -> files.readModelCall(call);
                        case RESULT -> files.readModelResult(result);
                        default -> throw new IllegalStateException("no outstanding learning publication");
                    };
                    readback = read.toCompletableFuture();
                }
                if (readback == null || !readback.isDone()) return null;
                var answer = readback.isCompletedExceptionally() ? null : readback.join();
                if (attempt.matches(answer, position)) return answer;
                if (answer != null && answer.state() == WriteState.CONFLICT) stop(Reason.STORAGE_UNAVAILABLE);
                else if (tick >= started + READ_RETRY) {
                    readback = null;
                    started = tick;
                }
                return null;
            }

            private void dispatchIntent(Optional<cc.research.generationrequest.Contract.Failure> feedback,
                                        Optional<Learning.Rejection> rejection) {
                if (!model.holds(slot)) {
                    stop(Reason.MODEL_UNAVAILABLE);
                    return;
                }
                packet = generationRequest.encode(attempt.quantity(), feedback, format);
                call = new Learning.Call(live, UUID.randomUUID(), rejection.isPresent() ? 2 : 1,
                    tick, packet.length, Learning.digest(packet), rejection, format);
                beginSave(LearningStep.CALL_INTENT, files.prepareModelCall(call));
            }

            private void receiveAnswer() {
                if (!response.isDone()) return;
                if (response.isCompletedExceptionally()) {
                    stop(Reason.MODEL_UNAVAILABLE);
                    return;
                }
                answered = response.join();
                if (answered.reply().state() != LocalModel.State.ANSWERED) {
                    stop(Reason.MODEL_UNAVAILABLE);
                    return;
                }
                outputBytes += answered.reply().bytes();
                if (outputBytes > 6_144) {
                    stop(Reason.ARTIFACT_INVALID);
                    return;
                }
                boolean checked = answered.evaluation() instanceof cc.research.generationrequest.Contract.Candidate;
                result = new Learning.Result(call, UUID.randomUUID(), tick, answered.reply().content(), checked,
                    new Learning.Charges(call.number(), inputBytes, outputBytes, checked ? 0 : 4));
                beginSave(LearningStep.RESULT, files.saveModelResult(result));
            }

            private void useResult() {
                if (answered.evaluation() instanceof cc.research.generationrequest.Contract.Failure failure) {
                    if (call.number() != 1 || tick == live.cutoff()) {
                        stop(Reason.ARTIFACT_INVALID);
                        return;
                    }
                    dispatchIntent(Optional.of(failure),
                        Optional.of(new Learning.Rejection(call.id(), result.responseDigest(), result.responseBytes())));
                    return;
                }
                if (files.permitsLearningTrial(attempt.request(), format) && player instanceof World
                    && player instanceof Learned.NativeWorld) {
                    prepare(Learning.Stage.DELIVER, result.proof(), live.cutoff());
                } else stop(Reason.UNSUPPORTED_PRIMITIVE);
            }

            private boolean repairReady() {
                if (!(player instanceof World world) || tick >= live.cutoff()) return false;
                var first = lookup.request().authorized().context();
                var fresh = new Context(scope, source.epoch(), id, generation, live.cutoff(),
                    new Budget(live.entry(), live.cutoff(), 0), first.sequence(), first.predecessor(), tick, false);
                var query = new Tasks.Read(fresh, source, command, attempt.grant());
                var observed = world.observe(query);
                return learning == this && phase == Phase.ACTIVE && valid(source) && fresh.tick() == tick
                    && observed instanceof Tasks.Facts facts && facts.request() == query
                    && facts.mature() >= attempt.quantity() && facts.space() >= attempt.quantity() && facts.carrying() > 0;
            }

            private void beginTrial(Ack confirmation) {
                if (priorCheck != null && !repairReady()) { stop(Reason.STALE_OBSERVATION); return; }
                var owned = graph.learnedLeases.claim(live, result, confirmation, tick).orElse(null);
                if (owned == null) {
                    stop(Reason.AUTHORITY_DENIED);
                    return;
                }
                if (!scheduler.admit(source.principal(), Run.this)) {
                    graph.learnedLeases.release(owned);
                    stop(Reason.BUDGET_EXHAUSTED);
                    return;
                }
                learners.remove(id, Run.this);
                release();
                closingDeadline = live.cutoff();
                var candidate = (cc.research.generationrequest.Contract.Candidate) answered.evaluation();
                nativeRun = new NativeRun(files, lookup, (World) player, (Learned.NativeWorld) player, owned, candidate);
            }

            void release() {
                if (released) return;
                released = true;
                model.release(slot);
            }

            void stop(Reason reason) {
                if (phase != Phase.ACTIVE) return;
                if (nativeRun != null) {
                    nativeRun.stop(reason);
                    return;
                }
                release();
                if (lastProof == null) {
                    var shell = reason == Reason.CANCELLED ? Shell.CANCELLED
                        : reason == Reason.INTERRUPTED ? Shell.INTERRUPTED : Shell.FAILED;
                    finish(shell, reason);
                    return;
                }
                var prior = stages.getLast();
                String code = reason == Reason.UNSUPPORTED_PRIMITIVE ? "CANDIDATE_CHECKED" : "LEARNING_STOPPED";
                stages.add(new Stage(Research, Binding.REAL, 4, code, lastProof, prior.output(),
                    UUID.randomUUID(), 2, tick - start, false));
                phase = Phase.CLOSING;
                value = null;
                write(Lifecycle.learning(id, trace, stages, closingDeadline - tick, reason), 1);
            }


        }

        private final class NativeRun {
            private enum Saving { CLAIM, PAIR, ROUTE, ACTION, RESULT, CONDITION, INVENTORY_TRANSFER, CROP_HARVEST, CONTACT_PICKUP }

            private final FileStore files;
            private final Lookup.View lookup;
            private final World world;
            private final Learned.NativeWorld nativeWorld;
            private final LearnedExecution claim;
            private final LearnedExecution.Request attempt;
            private final cc.research.generationrequest.Contract.Candidate candidate;
            private final LearnedTrial order;
            private final boolean linkedRepair;
            private Saving saving;
            private CompletableFuture<Ack> offered, checked;
            private java.util.function.Supplier<CompletionStage<Ack>> read;
            private long position, offeredAt, advancedAt = -1;
            private boolean opened;
            private BatchRoute.PairedTrip pairedTrip;
            private BatchRoute.SingleReturn returnRoute;
            private LearnedTrial.Action action;
            private LearnedTrial.Result outcome;
            private LearnedTrial.Condition condition;
            private Learned moving;
            private Learned arrived;
            private cc.execution.pickup.Contract.Carrier carrier;
            private Runnable pickupRelease;
            private cc.execution.pickup.Real picking;
            private Ack transferAck;
            private long pickupPosition;
            private Reason stopping;

            NativeRun(FileStore files, Lookup.View lookup, World world, Learned.NativeWorld nativeWorld,
                      LearnedExecution claim, cc.research.generationrequest.Contract.Candidate candidate) {
                this.files = files;
                this.lookup = lookup;
                this.world = world;
                this.nativeWorld = nativeWorld;
                this.claim = claim;
                this.attempt = claim.request();
                this.candidate = candidate;
                order = new LearnedTrial(claim, candidate);
                if (claim instanceof Learning.Trial trial) {
                    linkedRepair = trial.attempt().repair().isPresent();
                    offer(Saving.CLAIM, claim.position(), files.openLearnedTrial(trial), () -> files.readLearnedTrial(trial));
                } else {
                    var work = (LearnedWork) claim;
                    linkedRepair = files.usesRepairedMethod(work);
                    offer(Saving.CLAIM, claim.position(), files.openLearnedWork(work, false),
                        () -> files.openLearnedWork(work, true));
                }
            }

            private void offer(Saving mode, long sequence, CompletionStage<Ack> publication,
                               java.util.function.Supplier<CompletionStage<Ack>> readback) {
                saving = mode;
                position = sequence;
                offeredAt = tick;
                offered = publication.toCompletableFuture();
                read = readback;
                checked = null;
            }

            private Ack confirmed() {
                var result = completed(offered);
                if (attempt.matches(result, position)) return result;
                if (checked == null && (offered.isDone() || tick >= offeredAt + READ_RETRY)) {
                    checked = read.get().toCompletableFuture();
                }
                result = completed(checked);
                if (attempt.matches(result, position)) return result;
                if (checked != null && checked.isDone() && tick >= offeredAt + READ_RETRY) {
                    checked = null;
                    offeredAt = tick;
                }
                return null;
            }

            private Ack completed(CompletableFuture<Ack> future) {
                return future != null && future.isDone() && !future.isCompletedExceptionally() && !future.isCancelled()
                    ? future.join() : null;
            }

            private boolean current() {
                var catalog = files.learnedCatalog();
                boolean held = claim instanceof Learning.Trial trial ? graph.learnedLeases.held(trial)
                    : graph.learnedLeases.held((LearnedWork) claim);
                if (!valid(source) || generation != attempt.generation() || !held
                    || uncertainMotion.contains(attempt.grant().actor()) || !files.permitsLearning(attempt.grant())
                    || !files.eligible(scope, attempt.grant().actor()) || !catalog.authorized(lookup.request())
                    || catalog.revision(lookup.request()) != lookup.revision()) return false;
                var artifact = catalog.learned(lookup.request());
                return claim instanceof LearnedWork work ? artifact.filter(work::binds).isPresent()
                    : artifact.isEmpty() && files.permitsLearningTrial(attempt, candidate.format());
            }

            private boolean batched() {
                return order.sharedTrip() || order.singleReturn();
            }

            private boolean arrivalHeld() {
                if (arrived == null) return true;
                return batched() ? arrived.remainingArrivalTicks(tick) > 0 : arrived.arrivalHeld();
            }

            private boolean sharedPickupWindowOpen() {
                int delay = nativeWorld.freshDropPickupDelayTicks();
                return delay > 0 && arrived != null && claim.workEnd() - tick > delay
                    && arrived.remainingArrivalTicks(tick) > delay;
            }

            private boolean working() {
                return current() && arrivalHeld() && stopping == null && tick < claim.workEnd();
            }

            private void releasePickup() {
                var release = pickupRelease;
                pickupRelease = null;
                if (release != null) release.run();
            }

            private void releaseArrival() {
                releasePickup();
                var previous = arrived;
                arrived = null;
                if (previous != null) previous.releaseReservation();
            }

            void stop(Reason reason) {
                if (stopping == null) {
                    stopping = reason;
                    releaseArrival();
                }
            }

            void release() {
                releaseArrival();
                if (moving != null || order.pending().isPresent() && offered == null
                    || order.stopped().filter(LearnedTrial.Stopped::uncertain).isPresent()) {
                    holdMotion(attempt.grant().actor());
                }
                if (moving != null) {
                    try {
                        moving.cancel(tick);
                    } catch (RuntimeException failure) {
                        // The unresolved operation remains fenced.
                    } finally {
                        moving = null;
                    }
                }
                if (claim instanceof Learning.Trial trial) graph.learnedLeases.release(trial);
                else graph.learnedLeases.release((LearnedWork) claim);
            }

            void advance() {
                if (advancedAt == tick) return;
                advancedAt = tick;
                if (tick > claim.executionWindow().cutoff()) {
                    if (moving != null) moving.cancel(tick);
                    fail(Fence.UNCERTAIN);
                    return;
                }
                if (!current()) stop(Reason.AUTHORITY_DENIED);
                if (!arrivalHeld()) stop(Reason.ACTION_FAILED);
                if (tick >= claim.workEnd()) stop(Reason.BUDGET_EXHAUSTED);
                if (offered != null) {
                    var confirmation = confirmed();
                    if (confirmation == null) return;
                    var confirmedStep = saving;
                    saved(confirmation);
                    boolean continueNow = confirmedStep == Saving.RESULT && (batched() || linkedRepair)
                        || confirmedStep == Saving.CONDITION && batched();
                    if (continueNow && offered == null && !order.delivered() && working()) {
                        // The next physical arm still needs its own writer confirmation.
                        next();
                    }
                    return;
                }
                if (moving != null) {
                    var report = stopping == null ? moving.advance(tick, working()) : moving.requestStop(tick);
                    report.ifPresent(this::recordMotion);
                    return;
                }
                if (picking != null) {
                    var measured = picking.advance(tick);
                    if (measured.isPresent()) {
                        picking = null;
                        store(new LearnedTrial.Pickup(measured.orElseThrow()));
                    }
                    return;
                }
                if (transferAck != null) {
                    deposit();
                    return;
                }
                if (order.delivered()) {
                    finish(Reason.NONE);
                } else if (stopping != null) {
                    finish(stopping);
                } else if (order.sharedTrip() && order.route().isEmpty()
                        || order.singleReturn() && order.singleReturnRoute().isEmpty()) {
                    bindRoute();
                } else {
                    next();
                }
            }

            private void saved(Ack confirmation) {
                var step = saving;
                offered = null;
                switch (step) {
                    case CLAIM -> {
                        opened = true;
                        var previous = stages.getLast();
                        boolean ordinary = claim instanceof LearnedWork;
                        stages.add(new Stage(ordinary ? Coordination : Research, Binding.REAL, 4,
                            ordinary ? "LEARNED_WORK_ASSIGNED" : "LEARNED_CANDIDATE", claim.proof(),
                            previous.output(), UUID.randomUUID(), 2, tick - start, false));
                    }
                    case PAIR -> {
                        order.bind(pairedTrip);
                        pairedTrip = null;
                    }
                    case ROUTE -> {
                        order.bind(returnRoute);
                        returnRoute = null;
                    }
                    case ACTION, INVENTORY_TRANSFER, CROP_HARVEST, CONTACT_PICKUP -> {
                        if (step == Saving.CONTACT_PICKUP) {
                            order.observe(condition);
                            condition = null;
                        } else if (step == Saving.INVENTORY_TRANSFER || step == Saving.CROP_HARVEST) {
                            order.accept(outcome);
                            outcome = null;
                        }
                        order.arm(action);
                        if (working()) dispatch(confirmation);
                        else store(new LearnedTrial.Stopped(stopping == null ? Reason.BUDGET_EXHAUSTED : stopping, false));
                    }
                    case RESULT -> {
                        order.accept(outcome);
                        if (outcome.evidence() instanceof LearnedTrial.Pickup pickup) {
                            releasePickup();
                            if (pickup.report().held() == 1) pickupPosition = outcome.action().position();
                        }
                        order.stopped().ifPresent(stop -> stop(stop.reason()));
                        outcome = null;
                        action = null;
                    }
                    case CONDITION -> {
                        order.observe(condition);
                        condition = null;
                    }
                }
            }

            private Tasks.Read read(Tasks.Grant grant, boolean leafClock) {
                long boundary = claim.executionWindow().cutoff();
                long entry = leafClock ? boundary - Learning.ORDINARY_TICKS : claim.executionWindow().entry();
                var predecessor = leafClock ? trace : claim.lease();
                var context = new Context(scope, source.epoch(), id, generation, boundary,
                    new Budget(entry, boundary, Learning.SETTLEMENT_RESERVE), 1, predecessor, tick, false);
                return new Tasks.Read(context, source, lookup.request().authorized().intent(), grant);
            }

            private void bindRoute() {
                var request = read(attempt.grant(), false);
                var field = world.sources(request, false).orElse(null);
                var witness = world.sources(request, true).orElse(null);
                var destination = nativeWorld.destinationApproach(request).orElse(null);
                if (field == null || witness == null || destination == null
                    || !(world.observe(request) instanceof Tasks.Facts facts) || !working()) {
                    stop(Reason.STALE_OBSERVATION);
                    return;
                }
                var evidence = nativeWorld.batchEvidence(request, field, order.singleReturn()).orElse(null);
                if (evidence == null || !working()) {
                    stop(Reason.STALE_OBSERVATION);
                    return;
                }
                if (order.singleReturn()) {
                    bindSingleReturn(evidence, witness, facts, destination);
                    return;
                }
                pairedTrip = BatchRoute.pairedTrip(evidence, witness, facts, destination, order.sharedInstructionBound())
                    .orElse(null);
                if (pairedTrip == null || !order.permits(pairedTrip)) {
                    stop(Reason.ACTION_FAILED);
                    return;
                }
                offer(Saving.PAIR, pairedTrip.position(), files.learnedPair(claim, pairedTrip, false),
                    () -> files.learnedPair(claim, pairedTrip, true));
            }

            private void bindSingleReturn(BatchRoute.Evidence evidence, cc.execution.targetlookup.Contract.Scan witness,
                                          Tasks.Facts facts, Learned.Target destination) {
                var directed = evidence.withBothSourceApproaches();
                var estimates = nativeWorld.batchMotionEstimates(directed, destination);
                // Forecasts use the measured shared confirmation and physical pickup cadence.
                // Each native action still checks the real arrival and remaining clocks.
                var effects = new BatchRoute.EffectEstimate(23, 0);
                var reservation = new BatchRoute.ReservationTiming(60, 17, 17, 6, 1);
                returnRoute = BatchRoute.bindSingleReturn(directed, witness, facts, destination, estimates,
                    effects, reservation, visits -> cc.research.irvalidation.Real.singleReturnInstructionBound(
                        candidate.program(), attempt.quantity(), visits)).orElse(null);
                if (returnRoute == null || !working() || !order.permits(returnRoute)) {
                    stop(Reason.ACTION_FAILED);
                    return;
                }
                offer(Saving.ROUTE, returnRoute.position(), files.learnedRoute(claim, returnRoute, false),
                    () -> files.learnedRoute(claim, returnRoute, true));
            }

            private Optional<LearnedTrial.Source> crop(Tasks.Read request, Optional<Tasks.Point> exact) {
                var first = world.sources(request, false).orElse(null);
                var second = world.sources(request, true).orElse(null);
                if (first == null || second == null || first == second || first.request() != request
                    || second.request() != request || !first.equals(second) || !working()) return Optional.empty();
                var cells = new HashMap<>(first.cells());
                var retired = order.harvestedCells();
                cells.replaceAll((point, state) -> retired.contains(point)
                    || exact.filter(other -> !other.equals(point)).isPresent() ? Optional.empty() : state);
                var filtered = new cc.execution.targetlookup.Contract.Scan(request, first.revision(), first.x(),
                    first.y(), first.z(), cells);
                return new cc.execution.targetlookup.Real().select(request, filtered)
                    .map(sample -> new LearnedTrial.Source(sample.point(), sample.state(), sample.revision()));
            }

            private void next() {
                switch (order.next()) {
                    case OrderedCursor.Command next -> arm(next);
                    case OrderedCursor.Condition predicate -> {
                        var request = read(attempt.grant(), false);
                        Optional<Tasks.Facts> room = Optional.empty();
                        Optional<UUID> contactedDrop = Optional.empty();
                        if (predicate.guard().condition() == Fact.PICKUP_APPROACH_REQUIRED) {
                            var ticket = pickupTicket(UUID.randomUUID()).orElse(null);
                            if (ticket == null || carrier == null || !working()) {
                                stop(Reason.ACTION_FAILED);
                                return;
                            }
                            var contact = nativeWorld.pickupContact(carrier, ticket);
                            if (contact == Learned.PickupContact.WAITING) return;
                            if (contact != Learned.PickupContact.IN_REACH) {
                                stop(Reason.ACTION_FAILED);
                                return;
                            }
                            contactedDrop = Optional.of(ticket.source().entity());
                        }
                        if (predicate.guard().condition() == Fact.SPACE) {
                            if (!(world.observe(request) instanceof Tasks.Facts facts) || facts.request() != request) {
                                stop(Reason.STALE_OBSERVATION);
                                return;
                            }
                            room = Optional.of(facts);
                        }
                        condition = new LearnedTrial.Condition(predicate.ordinal(), predicate.guard().condition(),
                            tick, room, contactedDrop);
                        if (order.singleReturn() && contactedDrop.isPresent() && working()) {
                            var pickup = order.adjacentPickup(condition, UUID.randomUUID());
                            if (pickup.isPresent()) {
                                var contact = condition;
                                var intent = pickup.orElseThrow();
                                action = intent;
                                offer(Saving.CONTACT_PICKUP, intent.position(),
                                    files.learnedContactPickup(claim, contact, intent, false),
                                    () -> files.learnedContactPickup(claim, contact, intent, true));
                                return;
                            }
                        }
                        offer(Saving.CONDITION, condition.position(), files.learnedCondition(claim, condition, false),
                            () -> files.learnedCondition(claim, condition, true));
                    }
                    case OrderedCursor.Finished finished -> stop(finished == OrderedCursor.Finished.INSTRUCTION_LIMIT
                        ? Reason.BUDGET_EXHAUSTED : batched() ? Reason.ACTION_FAILED : Reason.ARTIFACT_INVALID);
                }
            }

            private void arm(OrderedCursor.Command next) {
                if (batched() && next.operation() == Operation.HARVEST && !sharedPickupWindowOpen()) {
                    stop(Reason.BUDGET_EXHAUSTED);
                    return;
                }
                var operation = UUID.randomUUID();
                Optional<Learned.Intent> movement = Optional.empty();
                if (next.operation() == Operation.WALK_SOURCE || next.operation() == Operation.WALK_DESTINATION) {
                    if (order.attempts() >= 32) {
                        stop(Reason.BUDGET_EXHAUSTED);
                        return;
                    }
                    var request = read(attempt.grant(), false);
                    Optional<Learned.Target> target;
                    if (order.singleReturn()) {
                        target = next.operation() == Operation.WALK_SOURCE ? order.nextVisit()
                            : order.singleReturnRoute().map(route -> route.plan().destination());
                    } else if (order.sharedTrip()) {
                        var route = order.route().orElseThrow();
                        target = Optional.of(next.operation() == Operation.WALK_SOURCE ? route.source() : route.destination());
                    } else if (next.operation() == Operation.WALK_SOURCE) {
                        target = crop(request, order.selected().map(LearnedTrial.Source::point)).map(cell ->
                            new Learned.Target(Learned.Purpose.SOURCE, cell.point(), cell.revision(), Optional.of(cell.state())));
                    } else {
                        target = nativeWorld.destinationApproach(request);
                    }
                    if (target.isEmpty()) {
                        stop(Reason.ACTION_FAILED);
                        return;
                    }
                    movement = Optional.of(new Learned.Intent(claim.executionWindow(), request, target.orElseThrow(),
                        operation, next.ordinal(), order.attempts(), order.travel(), true,
                        next.operation() == Operation.WALK_SOURCE));
                }
                action = new LearnedTrial.Action(next.ordinal(), next.operation(), operation, tick, movement);
                if (!order.permits(action)) {
                    stop(order.attempts() >= 32 ? Reason.BUDGET_EXHAUSTED : Reason.ARTIFACT_INVALID);
                    return;
                }
                offer(Saving.ACTION, action.position(), files.learnedAction(claim, action, false),
                    () -> files.learnedAction(claim, action, true));
            }

            private void dispatch(Ack confirmation) {
                switch (action.operation()) {
                    case OBSERVE -> {
                        if (batched()) observeBoundSource();
                        else crop(read(attempt.grant(), false), order.reachedSource())
                            .<LearnedTrial.Evidence>map(LearnedTrial.Crop::new)
                            .ifPresentOrElse(this::store, this::refuse);
                    }
                    case WALK_SOURCE, WALK_DESTINATION -> {
                        releaseArrival();
                        var intent = action.motion().orElseThrow();
                        var proof = new Learned.Confirmation(intent, confirmation);
                        var navigator = nativeWorld.learnedNavigation(proof, tick, this::working);
                        if (navigator.isEmpty()) refuse();
                        else {
                            moving = new Learned(intent, proof, tick, navigator.orElseThrow());
                            var report = moving.advance(tick, working());
                            report.ifPresent(this::recordMotion);
                        }
                    }
                    case HARVEST -> harvest();
                    case WALK_PICKUP -> refuse();
                    case PICKUP -> pickup(confirmation);
                    case INVENTORY -> nativeWorld.learnedInventory(read(attempt.grant(), false), this::working)
                        .<LearnedTrial.Evidence>map(value -> value).ifPresentOrElse(this::store, this::refuse);
                    case TRANSFER -> {
                        transferAck = confirmation;
                        if (order.singleReturn()) deposit();
                    }
                }
            }

            private void observeBoundSource() {
                var point = order.nextBatchSource().orElseThrow();
                var request = read(attempt.grant(), false);
                var first = world.sources(request, false).orElse(null);
                var second = world.sources(request, true).orElse(null);
                if (first == null || second == null || first == second || first.request() != request
                    || second.request() != request || !first.equals(second) || !working()) {
                    refuse();
                    return;
                }
                var observed = first.cells().get(point);
                if (observed == null) {
                    refuse();
                    return;
                }
                store(observed.<LearnedTrial.Evidence>map(state ->
                    new LearnedTrial.Crop(new LearnedTrial.Source(point, state, first.revision())))
                    .orElseGet(() -> new LearnedTrial.MissingCrop(point, first.revision())));
            }

            private void recordMotion(Learned.Report report) {
                var motion = moving;
                moving = null;
                if (report.outcome() == cc.execution.movement.Contract.Outcome.ARRIVED) {
                    if (motion.retainArrival()) arrived = motion;
                    else {
                        motion.releaseReservation();
                        stop(Reason.ACTION_FAILED);
                    }
                }
                store(new LearnedTrial.Motion(report));
            }

            private void harvest() {
                if (batched() && !sharedPickupWindowOpen()) {
                    stop(Reason.BUDGET_EXHAUSTED);
                    refuse();
                    return;
                }
                var selected = order.selected().orElseThrow();
                var original = attempt.grant();
                var cell = new Tasks.Grant(original.world(), original.principal(), original.actor(), original.dimension(),
                    original.key(), original.crop(), original.item(), original.source(), selected.point(), 1, 1,
                    original.destination(), original.target());
                var query = read(cell, true);
                var fresh = crop(query, Optional.of(selected.point())).orElse(null);
                if (fresh == null || !fresh.state().equals(selected.state())) {
                    refuse();
                    return;
                }
                var ticket = new cc.execution.harvest.Contract.Ticket(scope, id, trace, source.epoch(), generation,
                    claim.executionWindow().cutoff(), cell, Cells.Program.depositPin(cell.key()));
                var sample = new Cells.Sample(query, fresh.revision(), cell.dimension(), selected.point(), fresh.state(), true);
                carrier = null;
                var host = world.collectingHarvest(ticket, sample, this::rememberPickup);
                if (host.isEmpty() || !working()) {
                    refuse();
                    return;
                }
                try {
                    var measurement = host.orElseThrow().perform();
                    if (measurement == null || !measurement.ticket().equals(ticket)
                        || measurement.outcome() == cc.execution.harvest.Contract.Outcome.ARMED
                        || measurement.change().filter(change -> change.tick() != tick || change.revision() != fresh.revision()).isPresent()) {
                        uncertain();
                        return;
                    }
                    if (order.singleReturn() && measurement.outcome() == cc.execution.harvest.Contract.Outcome.HARVESTED
                        && pickupRelease == null) stop(Reason.ACTION_FAILED);
                    store(new LearnedTrial.Harvest(measurement));
                } catch (RuntimeException failure) {
                    uncertain();
                }
            }

            private void rememberPickup(cc.execution.pickup.Contract.Carrier captured) {
                carrier = captured;
                if (order.singleReturn() && arrived != null) {
                    long remaining = Math.min(claim.workEnd() - tick, arrived.remainingArrivalTicks(tick));
                    pickupRelease = nativeWorld.holdForConfirmedPickup(captured, remaining, this::working).orElse(null);
                }
            }

            private Optional<cc.execution.pickup.Contract.Ticket> pickupTicket(UUID operation) {
                return order.harvest().flatMap(harvest -> harvest.change().orElseThrow().drops().stream()
                    .filter(item -> item.item().equals(attempt.grant().item())).findFirst()
                    .map(drop -> new cc.execution.pickup.Contract.Ticket(harvest, operation, drop)));
            }

            private void pickup(Ack confirmation) {
                var ticket = pickupTicket(action.identity()).orElse(null);
                if (ticket == null || carrier == null) {
                    refuse();
                    return;
                }
                var proof = new cc.execution.pickup.Contract.Confirmation(ticket, confirmation);
                picking = cc.execution.pickup.Real.learned(ticket, proof, carrier, this::working, action.position()).orElse(null);
                if (picking == null) refuse();
            }

            private void deposit() {
                if (!working()) {
                    transferAck = null;
                    refuse();
                    return;
                }
                if (batched()) {
                    var ticket = order.batchDebit().orElseThrow();
                    var destination = nativeWorld.bindBatchDeposit(ticket, source);
                    if (destination.isEmpty()) return;
                    var confirmation = new BatchDeposit.Confirmation(ticket, transferAck);
                    transferAck = null;
                    store(new LearnedTrial.BatchTransfer(BatchDeposit.execute(ticket, confirmation,
                        destination.orElseThrow(), tick, this::working)));
                    return;
                }
                var ticket = new TransferTicket(order.held().orElseThrow(), action.identity(), pickupPosition);
                var witness = order.stockWitness();
                if (witness.isPresent()) {
                    var learned = new LearnedDeposit.Ticket(ticket, witness.orElseThrow());
                    var destination = nativeWorld.bindLearnedDeposit(learned, source);
                    if (destination.isEmpty()) return;
                    var result = LearnedDeposit.execute(learned, confirmedTransfer(ticket), destination.orElseThrow(),
                        tick, this::working);
                    store(new LearnedTrial.LearnedTransfer(result));
                    return;
                }
                var destination = world.bindDeposit(ticket, source);
                if (destination.isEmpty()) return;
                var transfer = new cc.execution.deposit.Real(ticket, confirmedTransfer(ticket),
                    destination.orElseThrow(), this::working);
                store(new LearnedTrial.Transfer(transfer.execute(tick)));
            }

            private TransferConfirmation confirmedTransfer(TransferTicket ticket) {
                var ack = transferAck;
                transferAck = null;
                // The verified operation position and the pickup custody sequence are distinct.
                var custody = new Ack(ack.run(), ack.scope(), ack.epoch(), ack.generation(), ack.revision(),
                    ack.expectedRevision(), ticket.pickupSequence() + 1, ack.state());
                return new TransferConfirmation(ticket, custody);
            }

            private void refuse() {
                store(new LearnedTrial.Stopped(stopping == null ? Reason.ACTION_FAILED : stopping, false));
            }

            private void uncertain() {
                store(new LearnedTrial.Stopped(Reason.ACTION_FAILED, true));
            }

            private void store(LearnedTrial.Evidence evidence) {
                outcome = order.withAdjacentReadGuard(new LearnedTrial.Result(action, tick, evidence));
                if (!order.permits(outcome)) {
                    boolean uncertain = !batched()
                        || action.operation() != Operation.OBSERVE && action.operation() != Operation.INVENTORY;
                    outcome = new LearnedTrial.Result(action, tick, new LearnedTrial.Stopped(Reason.ACTION_FAILED, uncertain));
                }
                if (outcome.foldsReadGuard() && evidence instanceof LearnedTrial.Crop
                    && working() && sharedPickupWindowOpen()) {
                    var harvest = order.adjacentHarvest(outcome, UUID.randomUUID());
                    if (harvest.isPresent()) {
                        var crop = outcome;
                        var intent = harvest.orElseThrow();
                        action = intent;
                        offer(Saving.CROP_HARVEST, intent.position(),
                            files.learnedCropHarvest(claim, crop, intent, false),
                            () -> files.learnedCropHarvest(claim, crop, intent, true));
                        return;
                    }
                }
                if (outcome.foldsReadGuard() && evidence instanceof LearnedTrial.Inventory && working()) {
                    var transfer = order.adjacentTransfer(outcome, UUID.randomUUID());
                    if (transfer.isPresent()) {
                        // Both original frames share one publication. Only its confirmation releases the debit.
                        var readResult = outcome;
                        var intent = transfer.orElseThrow();
                        action = intent;
                        offer(Saving.INVENTORY_TRANSFER, intent.position(),
                            files.learnedInventoryTransfer(claim, readResult, intent, false),
                            () -> files.learnedInventoryTransfer(claim, readResult, intent, true));
                        return;
                    }
                }
                offer(Saving.RESULT, outcome.position(), files.learnedResult(claim, outcome, false),
                    () -> files.learnedResult(claim, outcome, true));
            }

            boolean canAdmit(Status status) {
                return claim instanceof Learning.Trial && candidate.format() == Format.SEQUENTIAL
                    && order.delivered() && status.delivery().filter(value -> value.remaining() == 0).isPresent();
            }

            AdmissionConfirmation confirmAdmission(long cutoff) {
                var trial = (Learning.Trial) claim;
                var artifact = LearnedArtifact.from(trial, candidate);
                var offer = new LearnedArtifact.Offer(trial, artifact.pin(), tick);
                return new AdmissionConfirmation(offer, cutoff, () -> files.admitLearned(offer),
                    () -> files.readLearnedAdmission(offer));
            }

            private void finish(Reason reason) {
                if (!opened) {
                    fail(Fence.STORAGE);
                    return;
                }
                var last = stages.getLast();
                stages.add(new Stage(Execution, Binding.REAL, 5, claim instanceof LearnedWork ? "LEARNED_WORK" : "LEARNED_TRIAL",
                    claim.lease(), last.output(), UUID.randomUUID(), 2, tick - start, false));
                phase = Phase.CLOSING;
                value = null;
                write(Lifecycle.liveDelivery(id, trace, stages, order.projection(tick, reason), reason), 1);
            }
        }

        private record ModelAnswer(LocalModel.Reply reply, cc.research.generationrequest.Contract.Evaluation evaluation) {}

        private final class BoundedDelivery {
            final FileStore files;
            final DeliveryProgress.Demand demand;
            private DeliveryStep step;
            private CompletableFuture<Ack> pending;
            private DeliveryProgress.Continuation following;
            private cc.execution.pickup.Contract.Carrier carrier;
            private cc.execution.pickup.Contract.Ticket collection;
            private cc.execution.pickup.Real pickup;
            private TransferTicket transfer;
            private TransferConfirmation transferProof;
            private boolean touched;
            private Reason stop;
            private long waitForProof;

            BoundedDelivery(FileStore files,DeliveryProgress.Demand demand){
                this.files=files;this.demand=demand;
            }

            boolean started(){return step!=null;}

            private boolean authorized(){
                return valid(source) && accepted && admission==offer && phase==Phase.ACTIVE &&
                    generation==demand.generation() && tick<deadline-120 && stop==null &&
                    !uncertainMotion.contains(demand.grant().actor()) && claim!=null && graph.leases.held(claim) &&
                    claim.plan().trial() && claim.plan().decision().equals(id) && graph.current(claim.plan(),files) &&
                    files.eligible(scope,demand.grant().actor()) && files.supportsTwoCellDelivery(demand.grant()) &&
                    files.citizens(scope).villagers().equals(List.of(demand.grant().actor())) &&
                    files.lookup(scope,command).filter(demand.grant()::equals).isPresent();
            }

            boolean begin(Context execution){
                if(!authorized())return false;
                var read=new Tasks.Read(new Context(scope,demand.epoch(),id,demand.generation(),deadline,
                    execution.budget(),1,trace,tick,false),source,command,demand.grant());
                var observed=((World)player).observe(read);
                if(!(observed instanceof Tasks.Facts facts) || facts.request()!=read ||
                    facts.mature()!=demand.quantity() || facts.space()<demand.quantity() ||
                    facts.carrying()<1 || !authorized())return false;
                await(DeliveryStep.DECLARED,files.declareDelivery(demand,stages));
                return true;
            }

            private void await(DeliveryStep boundary,CompletionStage<Ack> write){
                step=boundary;
                pending=write.toCompletableFuture();
            }

            void advance(){
                if(stop!=null){finishAfterStop();return;}
                if(tick>=deadline-120){
                    var activity=pending!=null || step==DeliveryStep.DEPOSIT?
                        TimeoutActivity.COMPONENT_WAIT:TimeoutActivity.DISPATCH;
                    expired(TimeoutLimit.EXECUTION_WINDOW,activity,deadline-120);
                    stop(Reason.BUDGET_EXHAUSTED);
                    return;
                }
                if(!authorized()){stop(Reason.AUTHORITY_DENIED);return;}
                if(pending!=null){
                    if(!pending.isDone())return;
                    var confirmed=pending.join();
                    pending=null;
                    accept(confirmed);
                    return;
                }
                switch(step){
                    case HARVEST -> harvest();
                    case PICKUP -> pickup.advance(tick).ifPresent(this::picked);
                    case DEPOSIT -> advanceDeposit();
                    default -> stop(Reason.STORAGE_UNAVAILABLE);
                }
            }

            private int sequence(){
                return switch(step){
                    case DECLARED -> 1;
                    case PICKUP_ARMED -> following==null?1:4;
                    case DEPOSIT_ARMED -> following==null?2:5;
                    case RECEIPT -> following==null?2:6;
                    case SOURCE_RESERVED -> 3;
                    default -> throw new IllegalStateException("native step has no writer acknowledgement");
                };
            }

            private void accept(Ack answer){
                if(answer==null || !answer.committed() || answer.sequence()!=sequence() ||
                    !answer.run().equals(id) || !answer.scope().equals(scope) || answer.epoch()!=demand.epoch() ||
                    answer.generation()!=demand.generation() || answer.revision()!=1 || answer.expectedRevision()!=1){
                    stop(Reason.STORAGE_UNAVAILABLE);
                    return;
                }
                lastProgress=tick;
                switch(step){
                    case DECLARED,SOURCE_RESERVED -> step=DeliveryStep.HARVEST;
                    case PICKUP_ARMED -> {
                        var proof=new cc.execution.pickup.Contract.Confirmation(collection,answer);
                        if(following==null){
                            if(cc.execution.pickup.Real.authorized(collection,proof))
                                pickup=new cc.execution.pickup.Real(collection,proof,carrier,this::authorized);
                        }else pickup=cc.execution.pickup.Real.following(following,collection,proof,carrier,
                            this::authorized).orElse(null);
                        if(pickup==null)stop(Reason.STORAGE_UNAVAILABLE);
                        else step=DeliveryStep.PICKUP;
                    }
                    case DEPOSIT_ARMED -> {
                        var proof=new TransferConfirmation(transfer,answer);
                        if(!proof.confirms(transfer)){stop(Reason.STORAGE_UNAVAILABLE);return;}
                        transferProof=proof;
                        step=DeliveryStep.DEPOSIT;
                    }
                    case RECEIPT -> {
                        if(following==null)reserveOtherCell();
                        else stop(Reason.NONE);
                    }
                    default -> throw new IllegalStateException("unexpected delivery acknowledgement");
                }
            }

            private UUID operation(){
                var identity=UUID.randomUUID();
                if(unavailable(identity))throw new IllegalStateException("reused native operation identity");
                receipts.add(identity);
                return identity;
            }

            private Snapshot armed(Status status){
                return new Snapshot(scope,demand.epoch(),demand.generation(),1,status);
            }

            private Status pendingStatus(){
                return transition(id,trace,Phase.PENDING,List.of(),400,null);
            }

            private void harvest(){
                var context=new Context(scope,demand.epoch(),id,demand.generation(),deadline,
                    new Budget(start,deadline,120),5,stages.get(3).output(),tick,false);
                var earlier=touched;
                touched=true;
                carrier=null;
                pickup=null;
                var report=graph.boundedHarvest(context,claim,demand,following,files,(World)player,this::authorized,handle->{
                    if(carrier!=null)throw new IllegalStateException("duplicate native carrier");
                    carrier=Objects.requireNonNull(handle);
                });
                var outcome=report.outcome();
                if(outcome==cc.execution.harvest.Contract.Outcome.DENIED)touched=earlier;
                if(outcome!=cc.execution.harvest.Contract.Outcome.HARVESTED){
                    if(outcome==cc.execution.harvest.Contract.Outcome.UNCERTAIN)hold(report);
                    stop(Reason.TARGET_UNAVAILABLE);
                    return;
                }
                var drops=report.change().orElseThrow().drops();
                if(carrier==null || drops.stream().map(cc.execution.harvest.Contract.Drop::entity)
                        .anyMatch(Root.this::unavailable)){
                    hold(report);stop(Reason.INTERRUPTED);return;
                }
                for(var drop:drops)receipts.add(drop.entity());
                var item=drops.stream().filter(drop->drop.item().equals(demand.grant().item())).findFirst().orElseThrow();
                collection=new cc.execution.pickup.Contract.Ticket(report,operation(),item);
                if(following==null){
                    var intent=attach(pendingStatus(),new cc.execution.pickup.Contract.Report(collection,
                        cc.execution.pickup.Contract.Outcome.ARMED));
                    await(DeliveryStep.PICKUP_ARMED,Composition.armPickup(files,armed(intent))
                        .thenApply(cc.execution.pickup.Contract.Confirmation::ack));
                }else await(DeliveryStep.PICKUP_ARMED,files.armFollowingPickup(following,collection));
            }

            private void picked(cc.execution.pickup.Contract.Report result){
                if(result.held()!=1){stop(Reason.INTERRUPTED);return;}
                transfer=new TransferTicket(result,operation(),following==null?1:4);
                if(following==null){
                    var intent=attach(pendingStatus(),new TransferReport(transfer,TransferOutcome.ARMED));
                    await(DeliveryStep.DEPOSIT_ARMED,Composition.armDeposit(files,armed(intent))
                        .thenApply(TransferConfirmation::ack));
                }else await(DeliveryStep.DEPOSIT_ARMED,files.armFollowingDeposit(following,transfer));
            }

            private void advanceDeposit(){
                // The pickup is already durable at this point. Binding reads current native readiness.
                var destination=((World)player).bindDeposit(transfer,source).orElse(null);
                if(destination==null)return;
                var attempt=new cc.execution.deposit.Real(transfer,transferProof,destination,this::authorized);
                deposited(attempt.execute(tick));
            }

            private void deposited(TransferReport result){
                if(result.delivered()!=1){stop(Reason.INTERRUPTED);return;}
                await(DeliveryStep.RECEIPT,following==null?files.recordDelivery(demand,result):
                    files.recordFollowingDeposit(following,result));
            }

            private void reserveOtherCell(){
                var grant=demand.grant();
                var first=grant.first();
                var other=new Tasks.Point(first.x()+(grant.width()==2?1:0),first.y(),
                    first.z()+(grant.depth()==2?1:0));
                following=new DeliveryProgress.Continuation(demand,other,operation());
                await(DeliveryStep.SOURCE_RESERVED,files.reserveDelivery(following));
            }

            void holdActor(){
                if(touched)holdMotion(demand.grant().actor());
            }

            boolean sameOpening(Snapshot row){
                return row.revision()==1 && row.status().phase()==Phase.PENDING &&
                    row.scope().equals(scope) && row.status().run().equals(id) && row.status().trace().equals(trace) &&
                    row.epoch()==demand.epoch() && row.generation()==demand.generation();
            }

            Snapshot repairOffer(Snapshot opening){
                if(expected!=null){
                    var state=expected.status();
                    var clock=state.delivery().flatMap(DeliveryProgress.Recovered::live);
                    if(clock.isPresent()){
                        var boundary=clock.orElseThrow();
                        var reason=state.terminal().orElseThrow().reason();
                        if(files.liveDelivery(admission,boundary.observedTick(),boundary.settledTick(),reason)
                            .filter(expected::equals).isPresent())return expected;
                    }
                }
                return files.recoveredDelivery(admission).orElseGet(()->new Snapshot(scope,
                    demand.epoch()+1,demand.generation()+1,2,Lifecycle.interrupt(opening.status(),!touched)));
            }

            void stop(Reason reason){
                if(stop==null){
                    stop=reason;
                    waitForProof=Math.min(tick+20,deadline-100);
                }
                finishAfterStop();
            }

            private void finishAfterStop(){
                if(pending!=null && !pending.isDone() && tick<waitForProof)return;
                if(tick>deadline){
                    holdActor();
                    expected=repairOffer(admission);
                    fail(Fence.STORAGE);
                    return;
                }
                var closed=files.liveDelivery(admission,tick,Reason.NONE);
                if(closed.isEmpty()){
                    holdActor();
                    var reason=stop==Reason.NONE?Reason.INTERRUPTED:stop;
                    closed=files.liveDelivery(admission,tick,reason);
                    if(closed.isEmpty() && touched)closed=files.recoveredDelivery(admission);
                }
                phase=Phase.CLOSING;
                value=null;
                handoffs++;
                if(closed.isEmpty()){
                    if(touched){
                        expected=repairOffer(admission);
                        fail(Fence.STORAGE);
                    }else write(Lifecycle.command(id,trace,stages,deadline-tick,
                        new CommandReply(Answer.CELL_REFUSED)),1);
                    return;
                }
                expected=closed.orElseThrow();
                publication=Math.min(tick+100,deadline);
                ack=files.compareAndSet(scope,expected,1).toCompletableFuture();
            }
        }
        private boolean harvestAuthorized(){
            if(crop==null || !valid(source) || !accepted || admission!=offer || generation!=crop.generation()
                || phase!=Phase.ACTIVE || tick>=deadline-120 || uncertainMotion.contains(crop.grant().actor())
                || admission.status().harvest().filter(h->h.ticket().equals(crop) &&
                    h.outcome()==cc.execution.harvest.Contract.Outcome.ARMED).isEmpty())return false;
            var files=(cc.adapter.FileStore)store;
            return claim!=null && graph.leases.held(claim) && files.eligible(scope,crop.grant().actor())
                && files.citizens(scope).villagers().equals(List.of(crop.grant().actor()))
                && files.lookup(scope,command).filter(crop.grant()::equals).isPresent();
        }
        private boolean collectionAuthorized(){
            return harvestAuthorized() && claim.plan().trial() && claim.plan().decision().equals(id) &&
                claim.plan().program().collectsSource() && claim.plan().program().pin().equals(crop.pin()) &&
                graph.current(claim.plan(),(cc.adapter.FileStore)store);
        }
        private void armPickup(){
            var item=harvested.change().orElseThrow().drops().stream()
                .filter(d->d.item().equals(crop.grant().item())).findFirst().orElseThrow();
            var operationId=UUID.randomUUID();
            if(unavailable(operationId))throw new IllegalStateException("duplicate operation");
            receipts.add(operationId);
            var next=new cc.execution.pickup.Contract.Ticket(harvested,operationId,item);
            var status=attach(transition(id,trace,Phase.PENDING,List.of(),400,null),
                new cc.execution.pickup.Contract.Report(next,cc.execution.pickup.Contract.Outcome.ARMED));
            pickupIntent=new Snapshot(scope,source.epoch(),generation,1,status);
            collecting=next;
            pickupAck=Composition.armPickup((cc.adapter.FileStore)store,pickupIntent).toCompletableFuture();
        }
        private void collect(){
            if(!collectionAuthorized()){cancel(Reason.AUTHORITY_DENIED);return;}
            if(pickup==null){
                if(!pickupAck.isDone())return;
                var confirmation=pickupAck.join();
                if(!cc.execution.pickup.Real.authorized(collecting,confirmation)){
                    picked=new cc.execution.pickup.Contract.Report(collecting,
                        cc.execution.pickup.Contract.Outcome.UNCERTAIN);
                    finish(Shell.FAILED,Reason.STORAGE_UNAVAILABLE);
                    return;
                }
                lastProgress=tick;
                pickup=new cc.execution.pickup.Real(collecting,confirmation,carrier,this::collectionAuthorized);
                return;
            }
            var result=pickup.advance(tick);
            if(result.isEmpty())return;
            picked=result.get();
            if(picked.held()==1 && claim.plan().program().depositsAtTarget()){
                armDeposit();
                return;
            }
            phase=Phase.CLOSING;
            value=null;handoffs++;lastProgress=tick;
            var answer=picked.held()==1?Answer.PICKED_UP:Answer.PICKUP_REFUSED;
            write(Lifecycle.command(id,trace,stages,deadline-tick,new CommandReply(answer)),1);
        }
        private void armDeposit(){
            var operationId=UUID.randomUUID();
            if(unavailable(operationId))throw new IllegalStateException("duplicate operation");
            receipts.add(operationId);
            transfer=new cc.execution.deposit.Contract.TransferTicket(picked,operationId,
                pickupAck.join().ack().sequence());
            try{
                destination=((World)player).bindDeposit(transfer,source).orElse(null);
            }catch(RuntimeException unavailable){
                // Binding only observes World. Failure there cannot be an attempted transfer.
                destination=null;
            }
            if(destination==null){
                closeDeposit(new cc.execution.deposit.Contract.TransferReport(transfer,
                    cc.execution.deposit.Contract.TransferOutcome.DENIED));
                return;
            }
            var status=attach(transition(id,trace,Phase.PENDING,List.of(),400,null),
                new cc.execution.deposit.Contract.TransferReport(transfer,
                    cc.execution.deposit.Contract.TransferOutcome.ARMED));
            depositIntent=new Snapshot(scope,source.epoch(),generation,1,status);
            depositAck=Composition.armDeposit((cc.adapter.FileStore)store,depositIntent).toCompletableFuture();
        }
        private void transfer(){
            if(!collectionAuthorized()){cancel(Reason.AUTHORITY_DENIED);return;}
            if(deposit==null){
                if(!depositAck.isDone())return;
                var confirmation=depositAck.join();
                if(!confirmation.confirms(transfer)){
                    finish(Shell.FAILED,Reason.STORAGE_UNAVAILABLE);
                    return;
                }
                deposit=new cc.execution.deposit.Real(transfer,confirmation,destination,this::collectionAuthorized);
                lastProgress=tick;
            }
            closeDeposit(deposit.execute(tick));
        }
        private void closeDeposit(cc.execution.deposit.Contract.TransferReport result){
            deposited=result;
            phase=Phase.CLOSING;
            value=null;
            handoffs++;
            lastProgress=tick;
            var answer=result.delivered()==1?Answer.DEPOSITED:Answer.DEPOSIT_REFUSED;
            write(Lifecycle.command(id,trace,stages,deadline-tick,new CommandReply(answer)),1);
        }
        private boolean stillAuthorized(){
            return valid(source) && accepted && admission==offer && admission.status().motion()
                .filter(r->r.ticket().equals(ticket) && r.outcome()==Contract.Outcome.ARMED).isPresent()
                && generation==ticket.generation() && !uncertainMotion.contains(ticket.grant().actor())
                && claim!=null && graph.leases.held(claim) && claim.plan().decision().equals(id)
                && graph.current(claim.plan(),(cc.adapter.FileStore)store);
        }
        private void navigate(){
            if(claim==null || !graph.leases.held(claim)){
                motionResult(Optional.of(moving.cancel(tick)));
                return;
            }
            motionResult(moving.advance(tick,stillAuthorized()));
        }
        private void motionResult(Optional<Report> outcome){
            if(outcome.isEmpty()){
                var stopped=moving.stopping();
                if(stopped.isPresent() && phase!=Phase.CLEANUP){
                    if(stopped.get()==Contract.Outcome.TIMEOUT)
                        expired(tick==deadline-120?TimeoutLimit.EXECUTION_WINDOW:TimeoutLimit.OPERATION_WAIT,
                            TimeoutActivity.COMPONENT_WAIT,tick);
                    phase=Phase.CLEANUP;
                    cleanup=new CleanupToken(id,generation,Math.min(tick+20,deadline-100));
                }
                return;
            }
            report=outcome.get();
            if(phase==Phase.CLEANUP && report.outcome()==Contract.Outcome.UNCERTAIN && tick>=cleanup.deadline())
                expired(TimeoutLimit.CLEANUP,TimeoutActivity.CLEANUP_WAIT,cleanup.deadline());
            moving=null;
            if(report.outcome()==Contract.Outcome.CANCELLED){
                finish(stopReason==Reason.CANCELLED?Shell.CANCELLED:Shell.FAILED,stopReason);
                return;
            }
            value=null;
            phase=Phase.CLOSING;
            handoffs++;lastProgress=tick;
            var answer=report.outcome()==Contract.Outcome.ARRIVED?Answer.MOVE_ARRIVED:Answer.MOVE_STOPPED;
            write(Lifecycle.command(id,trace,stages,deadline-tick,new CommandReply(answer)),1);
        }
        void receiveCommand(Object output,Context context){
            if(!valid(source)){cancel(Reason.AUTHORITY_DENIED);return;}
            var purpose=command.purpose();
            CommandReply reply;
            if(stages.size()==1 && output instanceof Scoped subject){
                if(subject.simulated() || subject.permitted() || !command.equals(subject.intent())
                        || !scope.domain().equals(subject.domain()))throw new IllegalStateException("subject");
                if(purpose==Action.REQUEST){
                    if(!Tasks.request(command))throw new IllegalStateException("unregistered task");
                    var checked=inspect(context,subject);
                    if(checked instanceof Lookup.Request){forward(checked);return;}
                    reply=(CommandReply)checked;
                }else if(route.size()==2){
                    if(subject.actor()!=null || subject.reply().isPresent())throw new IllegalStateException("disclosure");
                    handoffs++;lastProgress=tick;
                    value=subject;
                    due=tick+delay;
                    return;
                }else{
                    reply=subject.reply().orElseThrow();
                    if(purpose instanceof Enrollment target){
                        if(reply.answer()==Answer.ENROLLED){
                            if(!target.villager().equals(subject.actor()) || !reply.villagers().equals(List.of(subject.actor())))
                                throw new IllegalStateException("enrollment target");
                            if(enrolling.putIfAbsent(subject.actor(),id)!=null)
                                reply=new CommandReply(Answer.ENROLLMENT_UNAVAILABLE);
                        }else if(subject.actor()!=null || reply.answer()!=Answer.ENROLLMENT_UNAVAILABLE)
                            throw new IllegalStateException("enrollment");
                    }else if(purpose!=Action.CITIZENS || subject.actor()!=null || reply.answer()!=Answer.CITIZENS)
                        throw new IllegalStateException("listing");
                }
            }else if(stages.size()==2 && output instanceof Lookup.View view &&
                    purpose==Action.REQUEST && view.request()==value && view.context()==context){
                forward(view);return;
            }else if(stages.size()==3 && output instanceof Lookup.Decision decision &&
                    purpose==Action.REQUEST && decision.input()==value){
                var input=decision.input();
                var request=input.view().request();
                if(repairIntent != null && input.observation().orElse(null) instanceof Tasks.Clearance){
                    reply = new CommandReply(Answer.LOOKUP_INCOMPATIBLE);
                }else if(input.observation().orElse(null) instanceof Tasks.Clearance access){
                    var policy=access.policy();
                    var revision=input.view().revision();
                    if(decision.route()==Route.RESOLVED){
                        var chosen=decision.selected().orElseThrow();
                        var saved=((cc.adapter.FileStore)store).catalog().method(request);
                        if(saved.isPresent() && chosen.pin().equals(policy.pin()) &&
                                saved.get().decision().equals(chosen.admission()) &&
                                saved.get().program().pin().equals(chosen.pin())){
                            forward(new Cells.Plan(request,saved.get().program(),revision,chosen.admission(),false));
                            return;
                        }
                        reply=new CommandReply(Answer.LOOKUP_INCOMPATIBLE);
                    }else if(decision.route()==Route.MISSING_IMPLEMENTATION && operation.equals("teach")){
                        if(policy.proposal().isPresent()){
                            forward(new Cells.Plan(request,policy.proposal().get(),revision,id,true));
                            return;
                        }
                        reply=new CommandReply(Answer.CELL_NO_MODEL);
                    }else reply=resolved(decision);
                } else if (decision.route() == Route.RESOLVED && operation.equals("work")
                    && input.observation().orElse(null) instanceof Tasks.Facts facts
                    && permitsLearning((FileStore) store, facts.request().grant())) {
                    if (startWork(decision)) return;
                    reply = new CommandReply(Answer.LOOKUP_INCOMPATIBLE);
                } else if (decision.route() == Route.MISSING_IMPLEMENTATION && operation.equals("teach")
                    && input.observation().orElse(null) instanceof Tasks.Facts facts
                    && permitsLearning((FileStore) store, facts.request().grant())) {
                    if (startLearning(decision, Optional.empty())) return;
                    reply = new CommandReply(Answer.CELL_NO_MODEL);
                } else if (operation.equals("repair") && decision.route() == Route.BLOCKED
                    && decision.reason() == Reason.ARTIFACT_QUARANTINED
                    && input.observation().orElse(null) instanceof Tasks.Facts facts
                    && permitsLearning((FileStore) store, facts.request().grant())) {
                    var actor = facts.request().grant().actor();
                    var origin = ((FileStore) store).repairFor(input.view().request(), id, repairIntent);
                    if (origin.isEmpty() || uncertainMotion.contains(actor) || settledTransfers.containsKey(actor)
                        || tick >= deadline - Learning.SETTLEMENT_RESERVE) reply = resolved(decision);
                    else if (startLearning(decision, origin)) return;
                    else reply = new CommandReply(Answer.CELL_NO_MODEL);
                } else reply=resolved(decision);
            }else if(stages.size()==4 && value instanceof Cells.Plan plan && output instanceof Optional<?> lease){
                if(lease.orElse(null) instanceof Cells.Claim owned && owned.plan()==plan && graph.leases.held(owned)){
                    claim=owned;forward(owned);return;
                }
                reply=new CommandReply(Answer.CELL_REFUSED);
            }else if(stages.size()==5 && value==claim && claim!=null && output instanceof Optional<?> result){
                boolean inventoryRead=claim.plan().program().readsInventory();
                reply=new CommandReply(inventoryRead?Answer.INVENTORY_REFUSED:Answer.CELL_REFUSED);
                if(inventoryRead && result.orElse(null) instanceof cc.execution.inventoryread.Contract.View view &&
                        view.ticket().claim()==claim && view.ticket().read().context().tick()==tick &&
                        context.tick()==tick && graph.leases.held(claim) &&
                        graph.current(claim.plan(),(cc.adapter.FileStore)store)){
                    reply=new CommandReply(view.result());
                }else if(!inventoryRead && result.orElse(null) instanceof Cells.Proof proof &&
                        proof.claim()==claim && graph.leases.held(claim) &&
                        context.tick()==tick && graph.current(claim.plan(),(cc.adapter.FileStore)store)){
                    if(bounded!=null && claim.plan().program().repeatsDelivery()){
                        if(bounded.begin(context))return;
                    }else if(claim.plan().program().harvestsSource() || claim.plan().program().collectsSource()){
                        if(harvestAuthorized() && harvested==null){
                            harvested=new cc.execution.harvest.Contract.Report(crop,
                                cc.execution.harvest.Contract.Outcome.UNCERTAIN);
                            harvested=graph.harvest(context,proof,crop,(cc.adapter.FileStore)store,(World)player,
                                this::harvestAuthorized,handle->{
                                    if(carrier!=null)throw new IllegalStateException("duplicate native carrier");
                                    carrier=Objects.requireNonNull(handle);
                                });
                            if(harvested.outcome()==cc.execution.harvest.Contract.Outcome.HARVESTED){
                                var ids=harvested.change().orElseThrow().drops().stream()
                                    .map(cc.execution.harvest.Contract.Drop::entity).toList();
                                if(ids.stream().anyMatch(Root.this::unavailable))
                                    harvested=new cc.execution.harvest.Contract.Report(crop,
                                        cc.execution.harvest.Contract.Outcome.UNCERTAIN,harvested.change());
                                else{
                                    receipts.addAll(ids);
                                    if(crop.collecting()){armPickup();return;}
                                }
                            }
                            reply=new CommandReply(harvested.outcome()==cc.execution.harvest.Contract.Outcome.HARVESTED?
                                Answer.HARVESTED:Answer.HARVEST_REFUSED);
                        }
                    }else if(claim.plan().program().movesSource()){
                        if(ticket!=null && stillAuthorized()){
                            var handle=graph.motion(context,proof,ticket,(cc.adapter.FileStore)store,(World)player);
                            if(handle.isPresent()){
                                // The only legal program is a single instruction with no previous attempt.
                                moving=new cc.execution.movement.Real(ticket,handle.get(),0,0);
                                navigate();
                                return;
                            }
                            reply=new CommandReply(Answer.MOVE_STOPPED);
                        }
                    }else{
                        var recommendation=new cc.research.admissiondecision.Real().assess(context,proof);
                        if(recommendation.isPresent())reply=new cc.knowledge.Real(((cc.adapter.FileStore)store).catalog())
                            .publish(context,claim.plan(),recommendation.get());
                    }
                }
            }else if(stages.size()==2 && output instanceof Inventory result
                    && !result.simulated() && value.equals(result.scope())){
                reply=result.reply().orElseThrow();
                if(purpose==Action.CATALOG ? reply.answer()!=Answer.CATALOG :
                        purpose!=Action.INFERENCE || reply.answer()!=Answer.INFERENCE_UNAVAILABLE)
                    throw new IllegalStateException("metadata");
            }else throw new IllegalStateException("command result");
            phase=Phase.CLOSING;
            value=null;
            handoffs++;lastProgress=tick;
            write(Lifecycle.command(id,trace,stages,deadline-tick,reply),1);
        }
        void advance(){
            boolean executionAttempted=false;
            try{
                if (pendingAdmission != null) {
                    pendingAdmission.observe(tick).ifPresent(this::completedAdmission);
                    return;
                }
                if(phase==Phase.CLEANUP){if(moving!=null)navigate();else clean();return;}
                if(phase==Phase.RECONCILING){
                    if(!readBack()&&tick>=closingDeadline){
                        expired(TimeoutLimit.HARD_DEADLINE,TimeoutActivity.CLOSE_READBACK,closingDeadline);
                        // The budget ended with the stored row unread: fence, free the slot, and keep reading.
                        fail(Fence.UNAVAILABLE);
                    }
                    return;
                }
                if(phase==Phase.PENDING && prepared!=null){advanceDecision();return;}
                if(phase==Phase.PENDING||phase==Phase.CLOSING){
                    if(tick>publication||ack.isCompletedExceptionally()){
                        if(tick>publication)publicationExpired();
                        if(accepted)reconcile();else fail(Fence.STORAGE);
                        return;
                    }
                    if(!ack.isDone()){
                        // A lost session revokes admission even while the reply is outstanding.
                        // Reconcile the opening while its original publication budget remains.
                        if(!accepted && !valid(source))fail(Fence.STORAGE);
                        else{
                            if(tick==publication)publicationExpired();
                            if(!accepted)checkExpiringStart();
                        }
                        return;
                    }
                    var answer=ack.join();
                    if(!match(expected,answer)){
                        if(!accepted)fail(Fence.STORAGE);
                        else if(tick==publication)publicationExpired();
                        return;
                    }
                    if(!answer.committed()){
                        if(accepted && answer.state()==WriteState.UNCERTAIN)reconcile();
                        else fail(Fence.STORAGE);
                        return;
                    }
                    if(phase==Phase.CLOSING){publish(expected.status());return;}
                    // Ownership transfers only at a matching commit in the original session.
                    // Once admitted, settlement is server-owned across disconnects.
                    if(!valid(source)){fail(Fence.STORAGE);return;}
                    admit();
                    return;
                }
                if (nativeRun != null) {
                    nativeRun.advance();
                    return;
                }
                if (pendingWork != null) {
                    pendingWork.advance();
                    return;
                }
                if (learning != null) {
                    learning.advance();
                    return;
                }
                if(moving!=null){navigate();return;}
                if(bounded!=null && bounded.started()){bounded.advance();return;}
                if(tick>=deadline-120){
                    expired(TimeoutLimit.EXECUTION_WINDOW,waiting==null && collecting==null?TimeoutActivity.DISPATCH:
                        TimeoutActivity.COMPONENT_WAIT,deadline-120);
                    cancel(Reason.BUDGET_EXHAUSTED);return;
                }
                if(depositIntent!=null){transfer();return;}
                if(collecting!=null){collect();return;}
                if(tick<due)return;
                int i=stages.size();
                var owner=route.get(i);
                var previous=i==0?null:route.get(i-1);
                boolean preview=command==null && (owner==Research&&previous==Resolver ||
                    previous==Research&&(owner==Execution||owner==Coordination) ||
                    previous==Knowledge&&owner==Coordination);
                UUID link=i==0?trace:stages.getLast().output();
                Context context=new Context(scope,source.epoch(),id,generation,deadline,
                    new Budget(start,deadline,120),i+1,link,tick,preview);
                long started=events==null?0:System.nanoTime();
                if(command!=null && !valid(source)){cancel(Reason.AUTHORITY_DENIED);return;}
                if (inspection != null && waiting == null) inspection.check(context, value);
                if (graph.records(inspection)) {
                    if (owner == Knowledge) inspection.verifyRecord(context, (Scoped) value);
                    if (owner == Coordination) inspection.verifyRecord(context, ((Inventory) value).scope());
                }
                if(preview && waiting==null){
                    if(inspection==null)throw new IllegalStateException("no dry request");
                    value=inspection.input(owner,context,value);
                }
                // A rejected inspection has not crossed the execution boundary.
                executionAttempted=owner==Execution && graph.needsIntent();
                if(command!=null && owner==Resolver && value instanceof Lookup.View view)value=current(context,view);
                Step<?> step=command!=null ? graph.command(owner,context,value,source,player,store,host)
                    : waiting==null ? graph.invoke(owner,context,value,inspection)
                    : graph.continuation(waiting).pollWork(context,waiting);
                long elapsed=events==null?0:System.nanoTime()-started;
                Stage s=step.stage();
                Binding binding=command!=null?Binding.REAL:mode==Mode.SIMULATION?Binding.SIMULATED:Binding.UNAVAILABLE;
                if(!link.equals(s.predecessor()) || s.sequence()!=i+1 || s.owner()!=owner || s.previewOnly()!=preview ||
                    s.binding()!=binding || s.output()==null || s.version()!=(command==null?1:2) || s.output().equals(trace) ||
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
                // A successful L1 preview must not claim or imply any work.
                if(executionAttempted && step instanceof Ready<?> ready &&
                    (!(ready.value() instanceof Progress p) || !p.simulated() || p.requested()!=0 ||
                     p.confirmed()!=0 || p.remaining()!=0 || p.phase()!=Phase.ACTIVE ||
                     p.reason()!=Reason.NONE || !NONE.equals(p.effects()))){
                    lostOutcome();
                    return;
                }
                if(step instanceof Halt<?> halt){
                    var failure=halt.failure();
                    var effects=distinct(failure.effects());
                    if(effects.certainty()==Certainty.UNCERTAIN){
                        uncertain(effects);
                    }else if(binding==Binding.UNAVAILABLE){
                        finish(Shell.UNAVAILABLE,failure.reason());
                    }else{
                        seal(new Terminal(Shell.FAILED,Optional.of(failure.outcome()),failure.reason(),
                            Optional.of(owner),binding,effects));
                    }
                }else if(command!=null && step instanceof Ready<?> ready){
                    receiveCommand(ready.value(),context);
                }else if(step instanceof Ready<?> ready&&mode==Mode.SIMULATION&&ready.value() instanceof Value sample&&sample.simulated()){
                    handoffs++;lastProgress=tick;
                    if (inspection != null) inspection.advance(s, sample);
                    value=sample;due=tick+delay;
                    if(stages.size()==route.size())finish(Shell.PREVIEW_COMPLETE,Reason.NONE);
                }else finish(Shell.FAILED,Reason.ARTIFACT_INVALID);
            }catch(RuntimeException ex){
                // An invalid or missing reply does not disprove the persisted intent.
                if(phase==Phase.ACTIVE && bounded!=null && bounded.started()){
                    bounded.stop(Reason.ACTION_FAILED);
                }else if(phase==Phase.ACTIVE && depositIntent!=null){
                    finish(Shell.FAILED,Reason.ACTION_FAILED);
                }else if(phase==Phase.ACTIVE && collecting!=null){
                    picked=new cc.execution.pickup.Contract.Report(collecting,
                        cc.execution.pickup.Contract.Outcome.UNCERTAIN);
                    finish(Shell.FAILED,Reason.ACTION_FAILED);
                }else if(phase==Phase.ACTIVE && crop!=null){
                    if(harvested!=null)harvested=new cc.execution.harvest.Contract.Report(crop,
                        cc.execution.harvest.Contract.Outcome.UNCERTAIN,harvested.change());
                    finish(Shell.FAILED,Reason.ACTION_FAILED);
                }else if((phase==Phase.ACTIVE || phase==Phase.CLEANUP) && ticket!=null){
                    stopNavigation();
                    if(report!=null)report=report.uncertain();
                    finish(Shell.FAILED,Reason.ACTION_FAILED);
                }else if(phase==Phase.CLEANUP || phase==Phase.ACTIVE && executionAttempted)lostOutcome();
                else if(phase==Phase.ACTIVE)finish(Shell.FAILED,Reason.ACTION_FAILED);
                else fail(Fence.STORAGE);
            }
        }
    }
}
