package cc.execution.pickup;

import cc.contract.DeliveryProgress.Continuation;
import java.util.*;
import java.util.function.BooleanSupplier;

/** Poll a native prerequisite only. Publishing the operation, dispatch and receipt are each single use. */
public final class Real implements Contract {
    private final Ticket ticket;
    private final Confirmation confirmed;
    private final Carrier carrier;
    private final BooleanSupplier current;
    private final long sequence;
    private long previous=-1;
    private Report result;

    public Real(Ticket ticket,Confirmation confirmed,Carrier carrier,BooleanSupplier current){
        this(ticket,confirmed,carrier,current,1);
    }
    private Real(Ticket ticket,Confirmation confirmed,Carrier carrier,BooleanSupplier current,long sequence){
        this.ticket=Objects.requireNonNull(ticket);
        this.confirmed=confirmed;this.carrier=carrier;this.current=current;this.sequence=sequence;
    }
    public static Optional<Real> following(Continuation reservation,Ticket ticket,Confirmation confirmation,
                                            Carrier carrier,BooleanSupplier current){
        if(!reservation.ticket().equals(ticket.origin().ticket()) || !authorized(ticket,confirmation,4))
            return Optional.empty();
        return Optional.of(new Real(ticket,confirmation,carrier,current,4));
    }
    public static Optional<Real> learned(Ticket ticket, Confirmation confirmation, Carrier carrier,
                                         BooleanSupplier current, long position) {
        if (position < 12 || !authorized(ticket, confirmation, position)) return Optional.empty();
        return Optional.of(new Real(ticket, confirmation, carrier, current, position));
    }

    /** The first pickup retains its revision-one confirmation. */
    public static boolean authorized(Ticket ticket,Confirmation confirmation){
        return authorized(ticket,confirmation,1);
    }
    private static boolean authorized(Ticket ticket,Confirmation confirmation,long sequence){
        return confirmation!=null && confirmation.confirms(ticket) && confirmation.ack().sequence()==sequence;
    }
    public Optional<Report> advance(long tick){
        if(result!=null)return Optional.of(result);
        result=new Report(ticket,Outcome.DENIED);
        try{
            if(!ticket.live(tick) || tick<=previous || !authorized(ticket,confirmed,sequence) ||
                carrier==null || !current.getAsBoolean())return Optional.of(result);
            previous=tick;
            var state=carrier.inspect(ticket);
            if(state==Readiness.WAIT){
                result=null;
                return Optional.empty();
            }
            if(state!=Readiness.READY || !current.getAsBoolean())return Optional.of(result);
            result=new Report(ticket,Outcome.UNCERTAIN);
            var reply=carrier.perform(ticket,tick,current);
            if(ticket.equals(reply.ticket()) && reply.outcome()!=Outcome.ARMED &&
                reply.change().map(c->c.tick()==tick).orElse(true)){
                result=reply;
                if(reply.outcome()==Outcome.COLLECTED && !current.getAsBoolean())
                    result=new Report(ticket,Outcome.UNCERTAIN,reply.change());
            }
        }catch(RuntimeException unknown){ /* preserve the last proven dispatch boundary */ }
        return Optional.of(result);
    }
}
