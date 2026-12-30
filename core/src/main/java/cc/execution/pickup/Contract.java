package cc.execution.pickup;

import cc.contract.Types.Ack;
import cc.execution.harvest.Contract.Drop;
import cc.execution.inventoryread.Contract.Stock;
import java.util.*;
import java.util.function.BooleanSupplier;

/** A separate operation on one freshly produced entity. Custody does not establish delivery. */
public interface Contract {
    record Ticket(cc.execution.harvest.Contract.Report origin,UUID operation,Drop source){
        public Ticket {
            Objects.requireNonNull(operation);
            var h=origin.ticket();
            if(!h.collecting() || origin.outcome()!=cc.execution.harvest.Contract.Outcome.HARVESTED ||
                !source.item().equals(h.grant().item()) || !origin.change().orElseThrow().drops().contains(source) ||
                operation.equals(h.run()) || operation.equals(h.trace()) ||
                origin.change().get().drops().stream().anyMatch(d->operation.equals(d.entity())))
                throw new IllegalArgumentException("pickup binding");
        }
        public boolean live(long tick){
            return tick>=origin.change().orElseThrow().tick() && tick<origin.ticket().deadline()-120;
        }
    }
    /** The substep retains public request revision one. An admission acknowledgement cannot substitute. */
    record Confirmation(Ticket ticket,Ack ack){
        public boolean confirms(Ticket expected){
            var h=expected.origin().ticket();
            return expected.equals(ticket) && ack.committed() && ack.sequence()>0 && ack.revision()==1 &&
                ack.expectedRevision()==1 && h.run().equals(ack.run()) && h.scope().equals(ack.scope()) &&
                ack.epoch()==h.epoch() && ack.generation()==h.generation();
        }
    }
    record Change(Ticket ticket,long tick,Stock before,Stock after,Optional<Drop> residual){
        public Change {
            Objects.requireNonNull(before);Objects.requireNonNull(after);Objects.requireNonNull(residual);
            if(!ticket.live(tick))throw new IllegalArgumentException("pickup time");
        }
    }
    enum Outcome { ARMED, DENIED, COLLECTED, UNCERTAIN }
    record Report(Ticket ticket,Outcome outcome,Optional<Change> change){
        public Report {
            Objects.requireNonNull(ticket);Objects.requireNonNull(outcome);
            if(change.isPresent() && (!ticket.equals(change.get().ticket()) ||
                    outcome==Outcome.ARMED || outcome==Outcome.DENIED) ||
                outcome==Outcome.COLLECTED && !cc.execution.custodyledger.Contract.balanced(change.orElseThrow()))
                throw new IllegalArgumentException("pickup evidence");
        }
        public Report(Ticket ticket,Outcome outcome){this(ticket,outcome,Optional.empty());}
        public int held(){return outcome==Outcome.COLLECTED?1:0;}
    }
    enum Readiness { WAIT, DENY, READY }
    /** Retained only by the live run. A cold read never reconstructs this reference. */
    interface Carrier {
        Readiness inspect(Ticket ticket);
        Report perform(Ticket ticket,long tick,BooleanSupplier current);
    }
    Optional<Report> advance(long tick);
}
