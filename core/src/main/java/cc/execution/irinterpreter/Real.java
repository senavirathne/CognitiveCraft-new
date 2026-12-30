package cc.execution.irinterpreter;

import cc.contract.Cells.*;
import cc.contract.Types.*;
import cc.contract.Lookup;
import cc.contract.Tasks;
import cc.contract.Ports.World;
import java.util.*;

/** Both evaluation modes use the same finite interpreter. No action port is called. */
public final class Real extends cc.Composition.Immediate implements Contract {
    private final java.util.function.Predicate<Claim> current;
    public Real(java.util.function.Predicate<Claim> current){
        super(Component.Execution,Binding.REAL);this.current=Objects.requireNonNull(current);
    }
    public Step<Optional<Proof>> execute(Context now,Claim claim,World world){
        if(!current.test(claim) || !Lookup.sameRun(now,claim.context(),5,now.predecessor()))
            return answer(now,Optional.empty());
        var plan=claim.plan();
        var original=plan.request().authorized();
        var first=original.context();
        var context=new Context(now.scope(),now.epoch(),now.run(),now.generation(),now.deadline(),now.budget(),
            1,first.predecessor(),now.tick(),false);
        var query=new Tasks.Read(context,original.subject(),original.intent(),original.grant());
        // Program construction verified the pin, every edge and the unique terminal.
        for(var body:plan.program().bodies()){
            if(body.program().equals("CALL target"))continue;
            if(!body.program().equals("READ target"))break;
            var sample=world.cell(query);
            if(sample.isEmpty() || sample.get().read()!=query || !current.test(claim))break;
            var witness=world.witness(query);
            if(witness.isEmpty() || witness.get().read()!=query || !current.test(claim))break;
            return answer(now,Optional.of(new Proof(claim,sample.get(),witness.get())));
        }
        return answer(now,Optional.empty());
    }
}
