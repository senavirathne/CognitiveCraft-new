package cc.research.admissiondecision;

import cc.contract.Cells.*;
import cc.contract.Types.*;
import cc.contract.Lookup;
import java.util.*;

/** A proposal, an old read or even a reused sample object is insufficient evidence. */
public final class Real implements Contract {
    public Optional<Result> assess(Context now,Proof proof){
        var claim=proof.claim();
        var plan=claim.plan();
        if(plan.program().movesSource() || plan.program().harvestsSource() || plan.program().collectsSource() || plan.program().readsInventory())return Optional.empty();
        var first=plan.request().authorized();
        var sample=proof.observed();
        var witness=proof.witness();
        var read=sample.read();
        if(!Lookup.sameRun(now,claim.context(),5,now.predecessor()) ||
            !Lookup.sameRun(read.context(),first.context(),1,first.context().predecessor()) ||
            read.context().tick()!=now.tick() || !read.context().run().equals(now.run()) ||
            !first.intent().equals(read.intent()) || !first.grant().equals(read.grant()) ||
            !first.subject().equals(read.subject()) || sample==witness ||
            sample.source()!=plan.program().selectsSource() ||
            read!=witness.read() || !sample.equals(witness))return Optional.empty();
        return Optional.of(new Result(plan.request().key(),plan.program(),plan.expected(),plan.decision(),
            now.run(),now.epoch(),now.generation(),now.tick(),now.deadline(),sample.dimension(),
            sample.point(),sample.revision(),sample.state(),witness.state()));
    }
}
