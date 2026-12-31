package cc.coordination.directassignment;

import cc.contract.Cells.*;
import cc.contract.Types.*;
import cc.contract.Learning;
import cc.contract.LearnedWork;
import cc.contract.Lookup;
import java.util.*;

/** Server-thread ownership. A lease can only be used or released by its exact holder. */
public final class Real implements Contract, Learning.Coordinator {
    private sealed interface Seat permits Planned, Learned, Ordinary {}
    private record Planned(Claim claim) implements Seat {}
    private record Learned(Learning.Trial claim) implements Seat {}
    private record Ordinary(LearnedWork claim) implements Seat {}

    private final Map<UUID,Seat> active=new HashMap<>();
    public Optional<Claim> claim(Plan plan,Context now){
        var request=plan.request();
        if(!Lookup.sameRun(now,request.authorized().context(),4,now.predecessor()))return Optional.empty();
        var candidate=new Claim(plan,now);
        return active.putIfAbsent(request.key().actor(),new Planned(candidate))==null?Optional.of(candidate):Optional.empty();
    }
    public boolean held(Claim claim){
        return active.get(claim.plan().request().key().actor()) instanceof Planned seat && seat.claim()==claim;
    }
    public boolean release(Claim claim){
        return held(claim) && active.remove(claim.plan().request().key().actor())!=null;
    }

    @Override public Optional<Learning.Trial> claim(Learning.Activation activation, Learning.Result checked,
                                          Ack confirmedActivation, long tick) {
        var attempt = activation.preparation().attempt();
        if (!attempt.matches(confirmedActivation, activation.position()) || tick < activation.entry()
            || tick >= activation.cutoff() - Learning.SETTLEMENT_RESERVE
            || activation.preparation().stage() != Learning.Stage.DELIVER) {
            return Optional.empty();
        }
        var claim = new Learning.Trial(activation, UUID.randomUUID(), checked.responseDigest(), tick);
        if (!claim.binds(checked)) return Optional.empty();
        return active.putIfAbsent(attempt.grant().actor(), new Learned(claim)) == null
            ? Optional.of(claim) : Optional.empty();
    }

    @Override public boolean held(Learning.Trial claim) {
        return active.get(claim.attempt().grant().actor()) instanceof Learned seat && seat.claim() == claim;
    }

    @Override public boolean release(Learning.Trial claim) {
        return held(claim) && active.remove(claim.attempt().grant().actor()) != null;
    }

    @Override public boolean claim(LearnedWork work) {
        return active.putIfAbsent(work.request().grant().actor(), new Ordinary(work)) == null;
    }

    @Override public boolean held(LearnedWork work) {
        return active.get(work.request().grant().actor()) instanceof Ordinary seat && seat.claim() == work;
    }

    @Override public boolean release(LearnedWork work) {
        return held(work) && active.remove(work.request().grant().actor()) != null;
    }
}
