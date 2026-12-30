package cc.execution.custodyledger;

import cc.contract.Outcomes.Effects;
import cc.execution.harvest.Contract.Ticket;
import cc.execution.pickup.Contract.Change;
import cc.execution.pickup.Contract.Report;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static cc.execution.inventoryread.Contract.gain;

/** Prove the observed change to this actor, item, operation and quantity. */
public interface Contract {
    static boolean balanced(Change c){
        var ticket=c.ticket();var source=ticket.source();
        if(!c.before().actor().equals(ticket.origin().ticket().grant().actor()) ||
            gain(c.before(),c.after(),source.item())!=1)return false;
        if(c.residual().isEmpty())return source.count()==1;
        var left=c.residual().get();
        return left.entity().equals(source.entity()) && left.item().equals(source.item()) &&
            left.count()==source.count()-1;
    }
    Report observe(Change change);

    record Demand(Ticket request, int quantity) {
        public Demand {
            Objects.requireNonNull(request);
            if (quantity < 1 || quantity > 8) throw new IllegalArgumentException("completion quantity");
        }
    }

    /** A deposit receipt extracted from a proven native transfer. */
    record DepositReceipt(Report pickup, UUID operation, long pickupSequence) {
        public DepositReceipt {
            Objects.requireNonNull(pickup);
            Objects.requireNonNull(operation);
            var request = pickup.ticket().origin().ticket();
            if (pickup.held() != 1 || pickupSequence < 1 || pickupSequence == Long.MAX_VALUE ||
                operation.equals(request.run()) || operation.equals(request.trace()) ||
                operation.equals(pickup.ticket().operation())) {
                throw new IllegalArgumentException("deposit receipt binding");
            }
        }
    }

    /** Derive proposed effects from the ordered prefix. Durable settlement governs visibility. */
    Effects completion(Demand demand, List<DepositReceipt> prefix);
}
