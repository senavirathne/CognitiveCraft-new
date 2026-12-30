package cc.execution.movement;

import java.util.*;

/** One server-thread attempt, sampled independently of navigation callbacks. */
public final class Real implements Contract {
    private final Ticket ticket;
    private final Navigator navigator;
    private final List<Position> path=new ArrayList<>(41);
    private final double remaining;
    private final int attempts;
    private long cutoff;
    private boolean sent;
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
            if(sent){
                sent=false;
                try{if(!navigator.stop())outcome=Outcome.UNCERTAIN;}
                catch(RuntimeException failure){outcome=Outcome.UNCERTAIN;}
            }
            terminal=new Report(ticket,outcome,path);
        }
        return terminal;
    }
    private Position sample(long tick){
        var at=navigator.position(tick);
        if(at.tick()!=tick)throw new IllegalStateException("stale motion");
        path.add(at);
        return at;
    }
    private Report turn(long tick,boolean authorized,boolean cancelled){
        if(terminal!=null)return terminal;
        try{
            if(path.isEmpty()){
                if(cancelled || !authorized || attempts>=32 || remaining<1 || tick<ticket.deadline()-400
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
            if(tick<previous.tick() || tick>previous.tick()+1 || tick>cutoff)return finish(Outcome.UNCERTAIN);
            var at=tick==previous.tick()?previous:sample(tick);
            double charged=Report.travel(path);
            if(charged>remaining || previous.distance(at)>1)return finish(Outcome.UNCERTAIN);
            if(cancelled)return finish(Outcome.CANCELLED);
            if(!authorized || !navigator.permitted())return finish(Outcome.REVOKED);
            if(at.reached(ticket.grant().first()))return finish(Outcome.ARRIVED);
            if(tick>=cutoff)return finish(Outcome.TIMEOUT);
            if(remaining-charged<1 || !navigator.following())return finish(Outcome.BLOCKED);
            return null;
        }catch(RuntimeException failure){return finish(Outcome.UNCERTAIN);}
    }
    public Optional<Report> advance(long tick,boolean authorized){
        return Optional.ofNullable(turn(tick,authorized,false));
    }
    public Report cancel(long tick){return turn(tick,false,true);}
}
