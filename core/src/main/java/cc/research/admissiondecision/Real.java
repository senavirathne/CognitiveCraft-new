package cc.research.admissiondecision;

import cc.contract.Cells.*;
import cc.contract.Types.*;
import cc.contract.Lookup;
import cc.contract.LearnedArtifact;
import cc.research.generationrequest.Contract.Instruction;
import cc.research.generationrequest.Contract.Operation;
import cc.research.generationrequest.Contract.Guard;
import cc.research.generationrequest.Contract.Repeat;
import cc.research.generationrequest.Contract.TripRepeat;
import java.util.*;

/** A proposal, an old read or even a reused sample object is insufficient evidence. */
public final class Real implements Contract {
    /** Count even optional transfers. Only an upper bound below demand proves
     * this defect. A blocked fixture or a failed dependency cannot prove it. */
    public OptionalInt shortfall(LearnedArtifact artifact, int demand) {
        if (demand < 1 || demand > 8) return OptionalInt.empty();
        try {
            var body = new cc.research.irvalidation.Real().validateLearned(artifact.body().program());
            if (!artifact.supports(body)) return OptionalInt.empty();
            int maximum = transfers(body, demand);
            return maximum < demand ? OptionalInt.of(maximum) : OptionalInt.empty();
        } catch (IllegalArgumentException unsupported) {
            return OptionalInt.empty();
        }
    }

    private int transfers(List<Instruction> body, int demand) {
        int count = 0;
        for (var instruction : body) {
            count += switch (instruction) {
                case Operation operation -> operation == Operation.TRANSFER ? 1 : 0;
                case Repeat repeat -> demand * transfers(repeat.body(), demand);
                case Guard guard -> transfers(guard.body(), demand);
                case TripRepeat ignored -> throw new IllegalArgumentException("nonsequential method");
            };
        }
        return count;
    }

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
