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
    private boolean authorized(Context now, Claim claim) {
        return current.test(claim) && Lookup.sameRun(now, claim.context(), 5, now.predecessor());
    }

    private static Tasks.Read query(Context now, Claim claim) {
        return query(now,claim,claim.plan().request().authorized().grant());
    }
    private static Tasks.Read query(Context now,Claim claim,Tasks.Grant grant){
        var original = claim.plan().request().authorized();
        var context = new Context(now.scope(), now.epoch(), now.run(), now.generation(), now.deadline(),
            now.budget(), 1, original.context().predecessor(), now.tick(), false);
        return new Tasks.Read(context, original.subject(), original.intent(), grant);
    }

    public Optional<Proof> boundedSource(Context now,Claim claim,World world,Tasks.Grant cell){
        if(!claim.plan().program().repeatsDelivery() || !authorized(now,claim))return Optional.empty();
        return source(claim,world,query(now,claim,cell));
    }
    private Optional<Proof> source(Claim claim,World world,Tasks.Read query){
        var lookup=new cc.execution.targetlookup.Real();
        var firstScan=world.sources(query,false);
        if(firstScan.isEmpty() || firstScan.get().request()!=query || !current.test(claim))
            return Optional.empty();
        var secondScan=world.sources(query,true);
        if(secondScan.isEmpty() || secondScan.get().request()!=query ||
            firstScan.get()==secondScan.get() || !firstScan.equals(secondScan) || !current.test(claim))
            return Optional.empty();
        var selected=lookup.select(query,firstScan.get());
        var checked=lookup.select(query,secondScan.get());
        if(selected.isEmpty() || !selected.equals(checked))return Optional.empty();
        return Optional.of(new Proof(claim,selected.get(),checked.get()));
    }

    @Override
    public Step<Optional<cc.execution.inventoryread.Contract.View>> readInventory(
            Context now, Claim claim, World world) {
        if (!claim.plan().trial() || !claim.plan().program().readsInventory() || !authorized(now, claim))
            return answer(now, Optional.empty());
        var ticket = new cc.execution.inventoryread.Contract.Ticket(claim, query(now, claim));
        return answer(now, new cc.execution.inventoryread.Real()
            .read(ticket, world, () -> authorized(now, claim)));
    }

    @Override
    public Step<Optional<Proof>> execute(Context now,Claim claim,World world){
        if(claim.plan().program().readsInventory() || !authorized(now,claim))
            return answer(now,Optional.empty());
        var plan=claim.plan();
        var query=query(now,claim);
        if(plan.program().selectsSource() || plan.program().movesSource() || plan.program().harvestsSource() || plan.program().collectsSource()){
            return answer(now,source(claim,world,query));
        }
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
