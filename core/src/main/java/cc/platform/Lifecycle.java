package cc.platform;
import cc.contract.Types.*;
import cc.execution.movement.Contract.Report;
import cc.contract.Outcomes.*;
import cc.contract.DeliveryProgress.Recovered;
import java.util.*;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import cc.contract.Ports.Storage;

public final class Lifecycle {
    public static final Effects NONE = new Effects(Certainty.UNTOUCHED,0,0,List.of());
    /** Why a run is fenced. Each cause has its own text so a fence is never mislabeled. */
    public enum Fence {
        STORAGE("storage failure"),UNAVAILABLE("storage unavailable"),UNCERTAIN("effects uncertain"),
        CLOCK("clock regressed"),CLEANUP("cleanup unconfirmed");
        private final String text;
        Fence(String text){this.text=text;}
    }
    /** A live host uses the same serialized writer for both decisions. A raw
     * Driver port can still model the original single-publication contract. */
    public interface AdmissionStore extends Storage {
        CompletionStage<Ack> prepare(Snapshot row,AtomicBoolean withdrawn);
        CompletionStage<Ack> accept(Snapshot row,AdmissionOffer decision);
    }
    /** Inspect one publication for the entire bounded reservation count. */
    public interface Reservations {
        default int count(){return 0;}
        default boolean includes(UUID run){return false;}
        boolean reserved(Status status);
    }
    /** One view per binding. Each preparation gets its own withdrawal flag. */
    public interface Retention {
        AtomicBoolean withdrawal();
        /** Only the bounded startup window can need corrections at first publication. */
        void watch(UUID world,Mode mode,Set<UUID> ids);
        /** Null means the cached answer no longer belongs to this scope and trace. */
        Status current(Scope scope,Status status);
        /** A position may need protection even when the old owner cannot see it. */
        Reservations reservations();
        default boolean retained(Scope scope,Status status){return current(scope,status)!=null;}
    }
    /** Only one of the owner and the writer can take the outstanding offer. */
    public static final class AdmissionOffer {
        private final AtomicBoolean available=new AtomicBoolean(true);
        public boolean claim(){return available.compareAndSet(true,false);}
    }
    private Lifecycle(){}
    public static Status transition(UUID run,UUID trace,Phase phase,List<Stage> stages,long left,Terminal terminal){
        String text=phase.name().toLowerCase(Locale.ROOT);
        if(phase==Phase.RECONCILING)text="reconciliation pending";
        if(terminal!=null)text=switch(terminal.shell()){
            case PREVIEW_COMPLETE -> "done (simulated)";
            case UNAVAILABLE -> "not available yet: "+terminal.owner().orElseThrow();
            case REAL_COMPLETE -> throw new IllegalStateException("unproved effect");
            default -> terminal.shell().name().toLowerCase(Locale.ROOT);
        };
        return status(text,run,trace,phase,stages,left,terminal);
    }
    private static String observation(CommandReply reply){
        var result=reply.observation().orElseThrow();
        var state=result.observed().display();
        if(!result.program().selectsSource())return state;
        var p=result.point();
        return state+" at "+p.x()+" "+p.y()+" "+p.z();
    }
    private static String inventory(CommandReply reply){
        var result=reply.inventory().orElseThrow();
        var item=result.item();
        var actor=result.actorInventory();
        var destination=result.destinationInventory();
        return "Inventory observed for "+item+". Actor stock "+actor.stock(item)+", room "+actor.room(item)
            +". Destination stock "+destination.stock(item)+", room "+destination.room(item)+".";
    }
    public static Status learning(UUID run, UUID trace, List<Stage> stages, long left, Reason reason) {
        String text = switch (reason) {
            case UNSUPPORTED_PRIMITIVE -> "Procedure checked, native trial unavailable";
            case MODEL_UNAVAILABLE -> "Learning model unavailable";
            case ARTIFACT_INVALID -> "Learning proposal rejected";
            case BUDGET_EXHAUSTED -> "Learning window expired";
            case CANCELLED -> "Learning cancelled";
            case INTERRUPTED -> "Learning interrupted";
            default -> "Learning stopped";
        };
        var shell = reason == Reason.CANCELLED ? Shell.CANCELLED
            : reason == Reason.INTERRUPTED ? Shell.INTERRUPTED : Shell.REFUSED;
        var terminal = new Terminal(shell, Optional.of(ResearchEnd.NOT_ADMITTED), reason,
            Optional.of(Component.Research), Binding.REAL, NONE);
        return status(text, run, trace, Phase.CLOSED, stages, left, terminal);
    }

    public static Status command(UUID run,UUID trace,List<Stage> stages,long left,CommandReply reply){
        String text=switch(reply.answer()){
            case INVENTORY_READ -> inventory(reply);
            case INVENTORY_REFUSED -> "Inventory unavailable";
            case PICKED_UP -> "Collected one item, delivery pending";
            case DEPOSITED -> "Delivered one item";
            case DEPOSIT_REFUSED -> "Collected one item, destination transfer unavailable";
            case PICKUP_REFUSED -> "Crop harvested, collection unavailable";
            case HARVESTED -> "Crop harvested";
            case HARVEST_REFUSED -> "Harvest unavailable";
            case MOVE_ARRIVED -> "Movement arrived";
            case MOVE_STOPPED -> "Movement stopped";
            case CELL_TRIAL -> "Observation admitted "+observation(reply);
            case CELL_READ -> "Observation reused "+observation(reply);
            case CELL_REFUSED -> "Observation unavailable";
            case CELL_NO_MODEL -> "Observation model unavailable";
            case ENROLLED -> "Enrolled "+reply.villagers().getFirst();
            case ENROLLMENT_UNAVAILABLE -> "Enrollment unavailable";
            case CITIZENS -> "Citizens ("+reply.total()+")"+(reply.total()==0?"":" "+reply.villagers())
                +(reply.total()>reply.villagers().size()?" (first 16)":"");
            case CATALOG -> "Catalog of request operations: work, organize, teach, address, identity, catalog, plan, history, share, strategy";
            case INFERENCE_UNAVAILABLE -> "Inference unavailable";
            case TASK_DENIED -> "Task access denied";
            case TASK_INVALID -> "Task input invalid";
            case TASK_ACTOR -> "Task actor unavailable";
            case TASK_TARGET -> "Task target unavailable";
            case TASK_REACH -> "Task reach unavailable";
            case TASK_SUPPLY -> "Task supply insufficient";
            case TASK_SPACE -> "Task destination full";
            case TASK_CARRY -> "Task carrier full";
            case TASK_OBSERVED -> "Task observed, execution unavailable";
            case LOOKUP_UNSUPPORTED -> "Task runtime unsupported";
            case LOOKUP_DENIED -> "Task access denied";
            case LOOKUP_STALE -> "Task observation expired";
            case LOOKUP_UNAVAILABLE -> "Task knowledge unavailable";
            case LOOKUP_INVALID -> "Task knowledge inventory invalid";
            case LOOKUP_QUARANTINED -> "Task method quarantined";
            case LOOKUP_BLOCKED -> "Task prerequisite unavailable";
            case LOOKUP_INCOMPATIBLE -> "Task method incompatible";
            case LOOKUP_MISSING -> "Task method missing";
            case LOOKUP_PLANNING -> "Task requires planning";
            case LOOKUP_KNOWN -> "Task method found, no execution";
            case LOOKUP_ACTOR -> "Task actor unavailable";
            case LOOKUP_TARGET -> "Task target unavailable";
            case LOOKUP_REACH -> "Task reach unavailable";
            case LOOKUP_SUPPLY -> "Task supply insufficient";
            case LOOKUP_SPACE -> "Task destination full";
            case LOOKUP_CARRY -> "Task carrier full";
        };
        var reason=switch(reply.answer()){
            case PICKUP_REFUSED,HARVEST_REFUSED,MOVE_STOPPED,CELL_REFUSED,INVENTORY_REFUSED,DEPOSIT_REFUSED -> Reason.TARGET_UNAVAILABLE;
            case CELL_NO_MODEL -> Reason.MODEL_UNAVAILABLE;
            case LOOKUP_UNAVAILABLE -> Reason.STORAGE_UNAVAILABLE;
            case LOOKUP_INVALID -> Reason.ARTIFACT_INVALID;
            case LOOKUP_QUARANTINED -> Reason.ARTIFACT_QUARANTINED;
            case LOOKUP_STALE -> Reason.STALE_OBSERVATION;
            case LOOKUP_UNSUPPORTED -> Reason.UNSUPPORTED_PRIMITIVE;
            case LOOKUP_BLOCKED,LOOKUP_MISSING,LOOKUP_PLANNING -> Reason.KNOWLEDGE_REQUIRED;
            case LOOKUP_INCOMPATIBLE -> Reason.DEPENDENCY_INCOMPATIBLE;
            case LOOKUP_ACTOR -> Reason.ACTOR_UNAVAILABLE;
            case LOOKUP_TARGET -> Reason.TARGET_UNAVAILABLE;
            case LOOKUP_REACH -> Reason.TARGET_INVALID;
            case LOOKUP_SUPPLY -> Reason.RESOURCE_MISSING;
            case LOOKUP_CARRY,LOOKUP_SPACE -> Reason.STORAGE_LIMIT_REACHED;
            case ENROLLMENT_UNAVAILABLE,TASK_DENIED,LOOKUP_DENIED -> Reason.AUTHORITY_DENIED;
            case TASK_INVALID -> Reason.REQUEST_INVALID;
            case TASK_ACTOR -> Reason.ACTOR_UNAVAILABLE;
            case TASK_TARGET,TASK_REACH -> Reason.TARGET_UNAVAILABLE;
            case TASK_SUPPLY -> Reason.RESOURCE_MISSING;
            case TASK_SPACE,TASK_CARRY -> Reason.STORAGE_LIMIT_REACHED;
            default -> Reason.NONE;
        };
        var terminal=reason==Reason.NONE?end(Shell.ANSWERED,reason,stages):end(Shell.REFUSED,reason,stages);
        var row=status(text,run,trace,Phase.CLOSED,stages,left,terminal);
        return new Status(run,trace,row.phase(),stages,row.remaining(),row.terminal(),row.message(),Optional.of(reply));
    }
    public static Status attach(Status base,Report report){
        return new Status(base.run(),base.trace(),base.phase(),base.stages(),base.remaining(),
            base.terminal(),base.message(),base.reply(),Optional.of(report));
    }
    public static Status attach(Status base,cc.execution.harvest.Contract.Report report){
        var terminal=base.terminal();
        if(report.outcome()==cc.execution.harvest.Contract.Outcome.HARVESTED){
            var row=terminal.orElseThrow();
            var ids=report.change().orElseThrow().drops().stream().map(cc.execution.harvest.Contract.Drop::entity).toList();
            // A harvest establishes provenance. No unit has been collected or delivered yet.
            terminal=Optional.of(new Terminal(row.shell(),row.last(),row.reason(),row.owner(),row.binding(),
                new Effects(Certainty.PARTIAL,0,1,ids)));
        }
        return new Status(base.run(),base.trace(),base.phase(),base.stages(),base.remaining(),
            terminal,base.message(),base.reply(),base.motion(),Optional.of(report));
    }
    public static Status attach(Status base,cc.execution.pickup.Contract.Report report){
        var terminal=base.terminal();
        var origin=report.ticket().origin();
        if(terminal.isPresent() && report.outcome()!=cc.execution.pickup.Contract.Outcome.UNCERTAIN){
            var row=terminal.get();
            var ids=new ArrayList<UUID>();
            for(var drop:origin.change().orElseThrow().drops())ids.add(drop.entity());
            if(report.held()==1)ids.add(report.ticket().operation());
            // Custody is a partial effect. Only a separately verified deposit can count as delivery.
            terminal=Optional.of(new Terminal(row.shell(),row.last(),row.reason(),row.owner(),row.binding(),
                new Effects(Certainty.PARTIAL,0,1,ids)));
        }
        return new Status(base.run(),base.trace(),base.phase(),base.stages(),base.remaining(),
            terminal,base.message(),base.reply(),base.motion(),Optional.of(origin),Optional.of(report));
    }
    public static Status attach(Status base,cc.execution.deposit.Contract.TransferReport report){
        var pickup=report.ticket().pickup();
        var state=attach(base,pickup);
        var terminal=report.outcome()==cc.execution.deposit.Contract.TransferOutcome.UNCERTAIN
            ?base.terminal():state.terminal();
        if(report.delivered()==1){
            var row=terminal.orElseThrow();
            var demand=new cc.execution.custodyledger.Contract.Demand(pickup.ticket().origin().ticket(),1);
            var receipt=new cc.execution.custodyledger.Contract.DepositReceipt(pickup,
                report.ticket().operation(),report.ticket().pickupSequence());
            var effects=new cc.execution.custodyledger.Real().completion(demand,List.of(receipt));
            terminal=Optional.of(new Terminal(row.shell(),row.last(),row.reason(),row.owner(),row.binding(),effects));
        }
        return new Status(state.run(),state.trace(),state.phase(),state.stages(),state.remaining(),
            terminal,state.message(),state.reply(),state.motion(),state.harvest(),state.pickup(),Optional.of(report));
    }
    /** PENDING at the storage boundary is an open execution intent. Without a
     * terminal, a restart cannot tell whether the effect or its cleanup ran. */
    public static Status interrupt(Status start,boolean neverDispatched){
        var terminal=end(Shell.INTERRUPTED,Reason.INTERRUPTED,start.stages());
        if(start.phase()==Phase.PENDING && !neverDispatched)
            terminal=new Terminal(Shell.INTERRUPTED,Optional.empty(),Reason.INTERRUPTED,
                Optional.empty(),Binding.REAL,new Effects(Certainty.UNCERTAIN,0,0,List.of()));
        var row=transition(start.run(),start.trace(),Phase.CLOSED,start.stages(),0,terminal);
        if(start.deposit().isPresent()){
            var receipt=start.deposit().get();
            var end=new Terminal(Shell.INTERRUPTED,Optional.empty(),Reason.INTERRUPTED,Optional.empty(),
                Binding.REAL,new Effects(Certainty.UNCERTAIN,0,0,List.of()));
            var stopped=transition(start.run(),start.trace(),Phase.CLOSED,List.of(),0,end);
            return attach(stopped,new cc.execution.deposit.Contract.TransferReport(receipt.ticket(),
                cc.execution.deposit.Contract.TransferOutcome.UNCERTAIN));
        }
        if(start.pickup().isPresent()){
            var end=new Terminal(Shell.INTERRUPTED,Optional.empty(),Reason.INTERRUPTED,Optional.empty(),
                Binding.REAL,new Effects(Certainty.UNCERTAIN,0,0,List.of()));
            var stopped=transition(start.run(),start.trace(),Phase.CLOSED,List.of(),0,end);
            return attach(stopped,new cc.execution.pickup.Contract.Report(start.pickup().get().ticket(),
                cc.execution.pickup.Contract.Outcome.UNCERTAIN));
        }
        if(start.harvest().isPresent())return attach(row,new cc.execution.harvest.Contract.Report(
            start.harvest().get().ticket(),neverDispatched?cc.execution.harvest.Contract.Outcome.DENIED:
                cc.execution.harvest.Contract.Outcome.UNCERTAIN));
        return start.motion().isEmpty()?row:attach(row,new Report(start.motion().get().ticket(),
            neverDispatched?cc.execution.movement.Contract.Outcome.DENIED:
                cc.execution.movement.Contract.Outcome.UNCERTAIN,List.of()));
    }
    /** A refusal never grants the server permission to dispatch or expose the ID. */
    public static Snapshot refuse(Snapshot prior,boolean settle){
        var old=prior.status();
        var terminal=settle?end(Shell.INTERRUPTED,Reason.AUTHORITY_DENIED,List.of()):null;
        var status=transition(old.run(),old.trace(),settle?Phase.CLOSED:Phase.RECONCILING,List.of(),0,terminal);
        return new Snapshot(prior.scope(),prior.epoch()+1,prior.generation()+1,prior.revision()+1,status);
    }
    public static boolean refused(Status status){
        return status.stages().isEmpty() && status.remaining()==0 &&
            (status.phase()==Phase.RECONCILING && status.terminal().isEmpty() ||
             status.phase()==Phase.CLOSED && status.terminal().filter(
                t->t.equals(end(Shell.INTERRUPTED,Reason.AUTHORITY_DENIED,List.of()))).isPresent());
    }
    public static boolean reserved(Status status){
        return status.phase()!=Phase.CLOSED ||
            status.terminal().orElseThrow().effects().certainty()==Certainty.UNCERTAIN;
    }
    /** A durable interrupted snapshot can still have unresolved effects. */
    public static Status recoveredDelivery(UUID run,UUID trace,Recovered result){
        if(result.live().isPresent())throw new IllegalArgumentException("expected cold delivery");
        return deliveryResult(run,trace,List.of(),0,result,
            result.remaining()==0?Reason.NONE:Reason.INTERRUPTED);
    }
    public static Status liveDelivery(UUID run,UUID trace,List<Stage> route,Recovered result,Reason reason){
        var boundary=result.live().orElseThrow();
        return deliveryResult(run,trace,route,result.deadline()-boundary.settledTick(),result,reason);
    }
    private static Status deliveryResult(UUID run,UUID trace,List<Stage> stages,long left,Recovered result,Reason reason){
        boolean complete=result.remaining()==0;
        if((reason==Reason.NONE)!=complete)throw new IllegalArgumentException("unbound delivery result reason");
        var effects=new Effects(complete?Certainty.PARTIAL:Certainty.UNCERTAIN,
            result.confirmed(),result.remaining(),result.receipts());
        var terminal=new Terminal(complete?Shell.ANSWERED:Shell.INTERRUPTED,Optional.empty(),
            reason,Optional.of(Component.Execution),Binding.REAL,effects);
        String answer=complete?"Delivered "+result.confirmed()+" items":
            "Delivered "+result.confirmed()+" of "+result.requested()+" items, unresolved delivery";
        var closed=status(answer,run,trace,Phase.CLOSED,stages,left,terminal);
        return new Status(run,trace,closed.phase(),closed.stages(),closed.remaining(),closed.terminal(),closed.message(),
            Optional.empty(),Optional.empty(),Optional.empty(),Optional.empty(),Optional.empty(),Optional.of(result));
    }
    public static Status visible(Status saved){
        if(saved.terminal().orElseThrow().effects().certainty()!=Certainty.UNCERTAIN)return saved;
        if(saved.delivery().isPresent())
            return new Status(saved.run(),saved.trace(),Phase.FENCED,saved.stages(),saved.remaining(),saved.terminal(),
                saved.message(),saved.reply(),saved.motion(),saved.harvest(),saved.pickup(),saved.deposit(),saved.delivery());
        return fenced(saved.run(),saved.trace(),saved.stages(),0,Fence.UNCERTAIN,saved.deposit().orElse(null));
    }
    public static Status fenced(UUID run,UUID trace,List<Stage> stages,long left,Fence cause){
        return status(cause.text,run,trace,Phase.FENCED,stages,left,null);
    }
    public static Status fenced(UUID run,UUID trace,List<Stage> stages,long left,Fence cause,
                                cc.execution.deposit.Contract.TransferReport deposit){
        if(deposit==null || deposit.change().isEmpty())return fenced(run,trace,stages,left,cause);
        // A measured change can survive uncertainty about settlement, without confirming delivery.
        var observed=new cc.execution.deposit.Contract.TransferReport(deposit.ticket(),
            cc.execution.deposit.Contract.TransferOutcome.UNCERTAIN,deposit.change());
        var view=status(cause.text+", inventory changes observed, delivery unconfirmed",
            run,trace,Phase.FENCED,stages,left,null);
        return attach(view,observed);
    }
    private static Status status(String text,UUID run,UUID trace,Phase phase,List<Stage> stages,long left,Terminal terminal){
        var message=new StringBuilder(text).append(" run ").append(run).append(" trace=").append(trace);
        for(Stage s:stages)message.append(" ").append(s.owner()).append("[").append(s.binding()).append("]")
            .append(s.previewOnly()?"(PREVIEW_ONLY)":"");
        message.append(" remaining=").append(Math.max(left,0));
        return new Status(run,trace,phase,stages,Math.max(0,left),Optional.ofNullable(terminal),message.toString());
    }
    public static Terminal end(Shell shell,Reason reason,List<Stage> stages){
        Stage last=stages.isEmpty()?null:stages.getLast();
        return new Terminal(shell,Optional.empty(),Optional.ofNullable(reason).orElse(Reason.NONE),
            Optional.ofNullable(last==null?null:last.owner()),last==null?Binding.REAL:last.binding(),NONE);
    }
}
