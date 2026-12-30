package cc.execution.movement;

import java.util.*;

/** One server-thread attempt. Path removal starts cleanup, it never proves physical rest. */
public final class Real implements Contract {
    private final Ticket ticket;
    private final Navigator navigator;
    private final List<Position> path=new ArrayList<>(61);
    private final double remaining;
    private final int attempts;
    private long cutoff,cleanupBy;
    private int workSamples;
    private boolean sent,stopped;
    private Outcome pending;
    private Report terminal;

    public Real(Ticket ticket,Navigator navigator,int attempts,double spent){
        this.ticket=Objects.requireNonNull(ticket);
        this.navigator=Objects.requireNonNull(navigator);
        if(attempts<0 || attempts>32 || !(spent>=0 && spent<=32))
            throw new IllegalArgumentException("movement budget");
        this.attempts=attempts;
        remaining=32-spent;
    }
    private Report finish(Outcome outcome){
        if(terminal==null){
            terminal=path.isEmpty()?new Report(ticket,outcome,path):
                new Report(ticket,outcome,path,workSamples==0?path.size():workSamples,stopped);
            pending=null;
        }
        return terminal;
    }
    private Report stop(Outcome outcome){
        if(!sent)return finish(outcome);
        sent=false;
        workSamples=path.size();
        try{stopped=navigator.stop();}
        catch(RuntimeException failure){stopped=false;}
        if(!stopped || outcome==Outcome.UNCERTAIN)return finish(Outcome.UNCERTAIN);
        pending=outcome;
        cleanupBy=Math.min(path.getLast().tick()+20,ticket.deadline()-100);
        return null;
    }
    private Position sample(long tick){
        var at=navigator.position(tick);
        if(at.tick()!=tick)throw new IllegalStateException("stale motion");
        path.add(at);
        return at;
    }
    private Report settle(long tick,boolean authorized,boolean cancelled){
        if(tick>cleanupBy || !navigator.isolated())return finish(Outcome.UNCERTAIN);
        if(cancelled)pending=Outcome.CANCELLED;
        if(pending==Outcome.ARRIVED && (!authorized || !navigator.permitted()))pending=Outcome.REVOKED;
        var prev=path.getLast();
        if(tick==prev.tick())return null;
        var at=sample(tick);
        if(prev.distance(at)>1 || Report.travel(path)>remaining)return finish(Outcome.UNCERTAIN);
        int n=path.size();
        if(n-workSamples>=2 && prev.distance(at)==0 && path.get(n-3).distance(at)==0){
            if(pending==Outcome.ARRIVED && !at.reached(ticket.grant().first()))
                return finish(Outcome.UNCERTAIN);
            return finish(pending);
        }
        return tick>=cleanupBy?finish(Outcome.UNCERTAIN):null;
    }
    private Report turn(long tick,boolean authorized,boolean cancelled){
        if(terminal!=null)return terminal;
        try{
            if(path.isEmpty()){
                if(cancelled || !authorized || attempts>=32 || remaining<2 || tick<ticket.deadline()-400
                    || tick>=ticket.deadline()-120 || !navigator.permitted())return finish(Outcome.DENIED);
                var first=sample(tick);
                var target=ticket.grant().first();
                if(first.reached(target) || first.distance(new Position(tick,target.x()+.5,target.y(),target.z()+.5))>remaining)
                    return finish(Outcome.BLOCKED);
                cutoff=Math.min(tick+40,ticket.deadline()-120);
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
            if(at.reached(ticket.grant().first()))return stop(Outcome.ARRIVED);
            if(tick>=cutoff)return stop(Outcome.TIMEOUT);
            // Keep room for the next bounded segment and one further block to brake.
            if(remaining-charged<2 || !navigator.following())return stop(Outcome.BLOCKED);
            return null;
        }catch(RuntimeException failure){return stop(Outcome.UNCERTAIN);}
    }
    public Optional<Report> advance(long tick,boolean authorized){
        return Optional.ofNullable(turn(tick,authorized,false));
    }
    public Optional<Report> requestStop(long tick){
        return Optional.ofNullable(turn(tick,false,true));
    }
    public Optional<Outcome> stopping(){return Optional.ofNullable(pending);}
    public Report cancel(long tick){
        if(terminal!=null)return terminal;
        if(path.isEmpty())return finish(Outcome.DENIED);
        // A shutdown cannot wait. Never infer a successful cleanup from a single final poll.
        if(sent && tick==path.getLast().tick()+1 && tick<=cutoff){
            try{sample(tick);}catch(RuntimeException ignored){}
        }
        return stop(Outcome.UNCERTAIN);
    }
}
