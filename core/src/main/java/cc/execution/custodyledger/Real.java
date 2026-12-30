package cc.execution.custodyledger;

import cc.execution.pickup.Contract.*;
import java.util.Optional;

/** Derive the actor's receipt from a synchronous native observation. Keep mismatches for recovery. */
public final class Real implements Contract {
    public Report observe(Change change){
        var ticket=change.ticket();
        int units=new cc.execution.inventoryread.Real().gained(change.before(),change.after(),ticket.source().item());
        return new Report(ticket,units==1 && Contract.balanced(change)?Outcome.COLLECTED:Outcome.UNCERTAIN,
            Optional.of(change));
    }
}
