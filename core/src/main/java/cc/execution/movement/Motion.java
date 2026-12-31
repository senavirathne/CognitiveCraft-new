package cc.execution.movement;

import cc.contract.Tasks.Point;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import static cc.execution.movement.Contract.*;

/** One server-thread attempt. Path removal starts cleanup, it never proves physical rest. */
final class Motion<R> {
    static final int PRESENCE_SAMPLES = 3;
    @FunctionalInterface
    interface Receipt<R> {
        R finish(Outcome outcome, List<Position> samples, int workSamples, boolean stopped);
    }

    private final Point target;
    private final long entry, workEnd, cleanupLimit;
    private final Receipt<R> receipt;
    private final Navigator navigator;
    private final Predicate<Position> reached, settledReach, prepareLanding;
    private final Predicate<Position> present;
    private final BooleanSupplier still, nativeOwnerBusy;
    private final boolean allowBrakingArrival;
    private final List<Position> path=new ArrayList<>(61);
    private final double remaining;
    private final int attempts;
    private long cutoff,cleanupBy;
    private long nativeWaitSince = -1, lastNativeWait = -1;
    private int workSamples;
    private boolean sent,stopped,observingPresence;
    private boolean settlingFinishedPath, reachedDuringBraking;
    private Outcome pending;
    private R terminal;

    Motion(Point target, long entry, long workEnd, long cleanupLimit, Navigator navigator,
           int attempts, double spent, Receipt<R> receipt) {
        this(target, entry, workEnd, cleanupLimit, navigator, attempts, spent, position -> position.reached(target),
            position -> position.reached(target), position -> false, () -> false, () -> false,
            position -> true, false, receipt);
    }

    Motion(Point target, long entry, long workEnd, long cleanupLimit, Navigator navigator,
           int attempts, double spent, Predicate<Position> reached, Predicate<Position> settledReach,
           Predicate<Position> present, BooleanSupplier still, BooleanSupplier nativeOwnerBusy,
           Predicate<Position> prepareLanding, boolean allowBrakingArrival, Receipt<R> receipt) {
        this.target = Objects.requireNonNull(target);
        this.navigator = Objects.requireNonNull(navigator);
        this.reached = Objects.requireNonNull(reached);
        this.settledReach = Objects.requireNonNull(settledReach);
        this.prepareLanding = Objects.requireNonNull(prepareLanding);
        this.present = Objects.requireNonNull(present);
        this.still = Objects.requireNonNull(still);
        this.nativeOwnerBusy = Objects.requireNonNull(nativeOwnerBusy);
        this.allowBrakingArrival = allowBrakingArrival;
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

    static long legEnd(long origin, long workEnd) {
        return origin + Math.min(40, workEnd - origin);
    }

    long nativeWaitSince() { return nativeWaitSince; }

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
    private Position position(long tick){
        var at=navigator.position(tick);
        if(at.tick()!=tick)throw new IllegalStateException("stale motion");
        return at;
    }
    private Position sample(long tick){
        var at=position(tick);
        path.add(at);
        return at;
    }
    private R observePresence(Position at) {
        observingPresence = true;
        if (!still.getAsBoolean()) {
            path.clear();
            return null;
        }
        if (!path.isEmpty()) {
            var previous = path.getLast();
            if (at.tick() < previous.tick()) {
                path.clear();
                return finish(Outcome.DENIED);
            }
            if (at.tick() == previous.tick()) return null;
            if (at.tick() != previous.tick() + 1 || previous.distance(at) != 0) path.clear();
        }
        path.add(at);
        return path.size() == PRESENCE_SAMPLES ? finish(Outcome.ARRIVED) : null;
    }
    private R settle(long tick,boolean authorized,boolean cancelled){
        if(tick>cleanupBy || !navigator.isolated())return finish(Outcome.UNCERTAIN);
        if (cancelled) {
            pending = Outcome.CANCELLED;
            settlingFinishedPath = false;
        }
        if ((pending == Outcome.ARRIVED || settlingFinishedPath) && (!authorized || !navigator.permitted())) {
            pending = Outcome.REVOKED;
            settlingFinishedPath = false;
        }
        var prev=path.getLast();
        if(tick==prev.tick())return null;
        var at=sample(tick);
        if(prev.distance(at)>1 || Report.travel(path)>remaining)return finish(Outcome.UNCERTAIN);
        if (settlingFinishedPath) {
            reachedDuringBraking = settledReach.test(at)
                && (reachedDuringBraking || reached.test(at) && tick <= cutoff && tick < workEnd);
        }
        int n=path.size();
        if(n-workSamples>=2 && prev.distance(at)==0 && path.get(n-3).distance(at)==0){
            if(pending==Outcome.ARRIVED && !settledReach.test(at))
                return finish(Outcome.UNCERTAIN);
            return finish(settlingFinishedPath && reachedDuringBraking ? Outcome.ARRIVED : pending);
        }
        return tick>=cleanupBy?finish(Outcome.UNCERTAIN):null;
    }
    private R turn(long tick,boolean authorized,boolean cancelled){
        if(terminal!=null)return terminal;
        try{
            if(path.isEmpty() || observingPresence){
                if (cancelled || !authorized || attempts >= 32 || remaining < 2 || tick < entry
                    || tick < lastNativeWait || nativeWaitSince < 0 && (tick >= workEnd || !navigator.permitted())) {
                    path.clear();
                    return finish(Outcome.DENIED);
                }
                if (nativeWaitSince >= 0 && tick >= legEnd(nativeWaitSince, workEnd)) {
                    path.clear();
                    return finish(Outcome.TIMEOUT);
                }
                if (tick == lastNativeWait) return null;
                var first = position(tick);
                if (nativeOwnerBusy.getAsBoolean()) {
                    if (nativeWaitSince < 0) nativeWaitSince = tick;
                    lastNativeWait = tick;
                    path.clear();
                    observingPresence = false;
                    return null;
                }
                if (nativeWaitSince >= 0 && !navigator.permitted()) {
                    path.clear();
                    return finish(Outcome.DENIED);
                }
                if (present.test(first)) return observePresence(first);
                path.clear();
                observingPresence=false;
                path.add(first);
                if(reached.test(first) || first.distance(new Position(tick,target.x()+.5,target.y(),target.z()+.5))>remaining)
                    return finish(Outcome.BLOCKED);
                cutoff = legEnd(nativeWaitSince < 0 ? tick : nativeWaitSince, workEnd);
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
            boolean readyToStop = prepareLanding.test(at);
            if(reached.test(at) && readyToStop)return stop(Outcome.ARRIVED);
            if(tick>=cutoff)return stop(Outcome.TIMEOUT);
            // Keep room for the next bounded segment and one further block to brake.
            if(remaining-charged<2)return stop(Outcome.BLOCKED);
            if (!navigator.following()) {
                settlingFinishedPath = allowBrakingArrival;
                return stop(Outcome.BLOCKED);
            }
            return null;
        }catch(RuntimeException failure){
            if(observingPresence){
                path.clear();
                return finish(Outcome.DENIED);
            }
            return stop(Outcome.UNCERTAIN);
        }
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
        if(observingPresence || path.isEmpty()){
            path.clear();
            return finish(Outcome.DENIED);
        }
        // A shutdown cannot wait. Never infer a successful cleanup from a single final poll.
        if(sent && tick==path.getLast().tick()+1 && tick<=cutoff){
            try{sample(tick);}catch(RuntimeException ignored){}
        }
        return stop(Outcome.UNCERTAIN);
    }
}
