package cc.execution.custodyledger;

import cc.execution.pickup.Contract.Change;
import cc.execution.pickup.Contract.Report;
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
}
