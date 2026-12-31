package cc.execution.harvest;

import cc.contract.Cells;
import cc.contract.DeliveryProgress;
import cc.contract.Lookup;
import cc.contract.Types.Context;
import cc.contract.Ports.World;
import java.util.*;
import java.util.function.BooleanSupplier;

/** One host turn. The caller retains the lease until durable settlement. */
public final class Real implements Contract {
    private final Ticket ticket;
    private final Context now;
    private final Cells.Proof proof;
    private final World world;
    private final BooleanSupplier current;
    private final DeliveryProgress.Demand bounded;
    private Report result;
    private final java.util.function.Consumer<cc.execution.pickup.Contract.Carrier> capture;

    public Real(Ticket ticket,Context now,Cells.Proof proof,World world,BooleanSupplier current){
        this(ticket,now,proof,world,current,null);
    }
    public Real(Ticket ticket,Context now,Cells.Proof proof,World world,BooleanSupplier current,
                java.util.function.Consumer<cc.execution.pickup.Contract.Carrier> capture){
        this(ticket,now,proof,world,current,capture,null);
    }
    private Real(Ticket ticket,Context now,Cells.Proof proof,World world,BooleanSupplier current,
                 java.util.function.Consumer<cc.execution.pickup.Contract.Carrier> capture,
                 DeliveryProgress.Demand bounded){
        this.capture=capture;
        this.ticket=Objects.requireNonNull(ticket);this.now=now;this.proof=proof;
        this.world=world;this.current=current;this.bounded=bounded;
    }
    public static Real bounded(DeliveryProgress.Demand demand,DeliveryProgress.Continuation following,
                               Context now,Cells.Proof proof,World world,BooleanSupplier current,
                               java.util.function.Consumer<cc.execution.pickup.Contract.Carrier> capture){
        if(following!=null && !demand.equals(following.demand()))
            throw new IllegalArgumentException("harvest reservation from another demand");
        var ticket=following==null?demand.firstTicket():following.ticket();
        return new Real(ticket,now,proof,world,current,capture,demand);
    }
    private boolean programMatches(Cells.Plan plan){
        var read=plan.request().authorized();
        if(bounded==null)
            return ticket.pin().equals(plan.program().pin()) && ticket.grant().equals(read.grant());
        return bounded.pin().equals(plan.program().pin()) && bounded.grant().equals(read.grant()) &&
            bounded.quantity()==2 && read.quantity()==2 && plan.program().repeatsDelivery();
    }
    private boolean ready(){
        var claim=proof.claim();
        var plan=claim.plan();
        var read=plan.request().authorized();
        var sample=proof.observed();
        var query=sample.read();
        return ticket.matches(now) && plan.trial() && plan.decision().equals(ticket.run()) &&
            (ticket.collecting()?capture!=null && plan.program().collectsSource():plan.program().harvestsSource()) &&
            programMatches(plan) && ticket.trace().equals(read.context().predecessor()) &&
            Lookup.sameRun(now,claim.context(),5,now.predecessor()) &&
            Lookup.sameRun(query.context(),read.context(),1,ticket.trace()) && query.context().tick()==now.tick() &&
            query.intent().equals(read.intent()) && query.grant().equals(ticket.grant()) &&
            query.subject().equals(read.subject()) && sample.source() && sample.point().equals(ticket.grant().first()) &&
            proof.witness()!=sample && proof.witness().read()==query && sample.equals(proof.witness()) &&
            current.getAsBoolean();
    }
    public Report execute(){
        if(result!=null)return result;
        result=new Report(ticket,Outcome.DENIED);
        if(!ready())return result;
        var action=ticket.collecting()?world.collectingHarvest(ticket,proof.observed(),capture):
            world.harvest(ticket,proof.observed());
        if(action.isEmpty() || !ready())return result;
        // Once submitted, loss of a reply never means an untouched source.
        result=new Report(ticket,Outcome.UNCERTAIN);
        try{
            var answer=action.get().perform();
            if(!answer.ticket().equals(ticket) || answer.outcome()==Outcome.ARMED)return result;
            if(answer.change().isPresent()){
                var c=answer.change().get();
                if(c.tick()!=now.tick() || c.revision()!=proof.observed().revision() ||
                    !c.before().equals(proof.observed().state()))return result;
            }
            if(answer.outcome()==Outcome.HARVESTED && !current.getAsBoolean())
                return result=new Report(ticket,Outcome.UNCERTAIN,answer.change());
            result=answer;
        }catch(RuntimeException unknown){ /* retain the unresolved operation */ }
        return result;
    }
}
