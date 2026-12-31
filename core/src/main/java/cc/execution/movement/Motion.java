package cc.execution.movement;

import cc.contract.Tasks.Point;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import static cc.execution.movement.Contract.*;

/** One server-thread attempt. Path removal starts cleanup, it never proves physical rest. */
final class Motion<R> {
    @FunctionalInterface
    interface Receipt<R> {
        R finish(Outcome outcome, List<Position> samples, int workSamples, boolean stopped);
    }

    private final Point target;
    private final long entry, workEnd, cleanupLimit;
    private final Receipt<R> receipt;
    private final Navigator navigator;
    private final List<Position> path=new ArrayList<>(61);
    private final double remaining;
    private final int attempts;
    private long cutoff,cleanupBy;
    private int workSamples;
    private boolean sent,stopped;
    private Outcome pending;
    private R terminal;

    Motion(Point target, long entry, long workEnd, long cleanupLimit, Navigator navigator,
           int attempts, double spent, Receipt<R> receipt) {
        this.target = Objects.requireNonNull(target);
        this.navigator = Objects.requireNonNull(navigator);
        this.receipt = Objects.requireNonNull(receipt);
        this.entry = entry;
        this.workEnd = workEnd;
        this.cleanupLimit = cleanupLimit;
        if (attempts < 0 || attempts > 32 || !(spent >= 0 && spent <= 32)
            || entry < 0 || workEnd <= entry || cleanupLimit < workEnd) {
            throw new IllegalArgumentException("movement budget");
        }
        this.attempts = attempts;
        remaining = 32 - spent;
    }

    private R finish(Outcome outcome) {
        if (terminal == null) {
            int work = path.isEmpty() ? -1 : workSamples == 0 ? path.size() : workSamples;
            terminal = receipt.finish(outcome, path, work, stopped);
            pending = null;
        }
        return terminal;
    }

    private R stop(Outcome outcome){
        if(!sent)return finish(outcome);
        sent=false;
        workSamples=path.size();
        try{stopped=navigator.stop();}
        catch(RuntimeException failure){stopped=false;}
        if(!stopped || outcome==Outcome.UNCERTAIN)return finish(Outcome.UNCERTAIN);
        pending=outcome;
        cleanupBy=Math.min(path.getLast().tick()+20,cleanupLimit);
        return null;
    }
    private Position sample(long tick){
        var at=navigator.position(tick);
        if(at.tick()!=tick)throw new IllegalStateException("stale motion");
        path.add(at);
        return at;
    }
    private R settle(long tick,boolean authorized,boolean cancelled){
        if(tick>cleanupBy || !navigator.isolated())return finish(Outcome.UNCERTAIN);
        if(cancelled)pending=Outcome.CANCELLED;
        if(pending==Outcome.ARRIVED && (!authorized || !navigator.permitted()))pending=Outcome.REVOKED;
        var prev=path.getLast();
        if(tick==prev.tick())return null;
        var at=sample(tick);
        if(prev.distance(at)>1 || Report.travel(path)>remaining)return finish(Outcome.UNCERTAIN);
        int n=path.size();
        if(n-workSamples>=2 && prev.distance(at)==0 && path.get(n-3).distance(at)==0){
            if(pending==Outcome.ARRIVED && !at.reached(target))
                return finish(Outcome.UNCERTAIN);
            return finish(pending);
        }
        return tick>=cleanupBy?finish(Outcome.UNCERTAIN):null;
    }
    private R turn(long tick,boolean authorized,boolean cancelled){
        if(terminal!=null)return terminal;
        try{
            if(path.isEmpty()){
                if(cancelled || !authorized || attempts>=32 || remaining<2 || tick<entry
                    || tick>=workEnd || !navigator.permitted())return finish(Outcome.DENIED);
                var first=sample(tick);
                if(first.reached(target) || first.distance(new Position(tick,target.x()+.5,target.y(),target.z()+.5))>remaining)
                    return finish(Outcome.BLOCKED);
                cutoff=Math.min(tick+40,workEnd);
                sent=true;
                if(!navigator.start()){sent=false;return finish(Outcome.BLOCKED);}
                return null;
            }
            var previous=path.getLast();
            if(tick<previous.tick() || tick>previous.tick()+1)return stop(Outcome.UNCERTAIN);
            if(pending!=null)return settle(tick,authorized,cancelled);
            if(tick>cutoff)return stop(Outcome.UNCERTAIN);
            var at=tick==previous.tick()?previous:sample(tick);
            double charged=Report.travel(path);
            if(charged>remaining || previous.distance(at)>1)return stop(Outcome.UNCERTAIN);
            if(cancelled)return stop(Outcome.CANCELLED);
            if(!authorized || !navigator.permitted())return stop(Outcome.REVOKED);
            if(at.reached(target))return stop(Outcome.ARRIVED);
            if(tick>=cutoff)return stop(Outcome.TIMEOUT);
            // Keep room for the next bounded segment and one further block to brake.
            if(remaining-charged<2 || !navigator.following())return stop(Outcome.BLOCKED);
            return null;
        }catch(RuntimeException failure){return stop(Outcome.UNCERTAIN);}
    }
    public Optional<R> advance(long tick,boolean authorized){
        return Optional.ofNullable(turn(tick,authorized,false));
    }
    public Optional<R> requestStop(long tick){
        return Optional.ofNullable(turn(tick,false,true));
    }
    public Optional<Outcome> stopping(){return Optional.ofNullable(pending);}
    public R cancel(long tick){
        if(terminal!=null)return terminal;
        if(path.isEmpty())return finish(Outcome.DENIED);
        // A shutdown cannot wait. Never infer a successful cleanup from a single final poll.
        if(sent && tick==path.getLast().tick()+1 && tick<=cutoff){
            try{sample(tick);}catch(RuntimeException ignored){}
        }
        return stop(Outcome.UNCERTAIN);
    }
}
