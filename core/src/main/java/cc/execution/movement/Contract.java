package cc.execution.movement;

import cc.contract.Cells;
import cc.contract.Tasks;
import cc.contract.Types.*;
import java.util.*;

/** One non-replayable navigation attempt. Persistent evidence confers no runtime authority. */
public interface Contract {
    record Ticket(Scope scope,UUID run,UUID trace,long epoch,long generation,long deadline,
                  Tasks.Grant grant,String pin) {
        public Ticket {
            Objects.requireNonNull(run);Objects.requireNonNull(trace);
            if(scope.mode()!=Mode.PRODUCTION || !scope.world().equals(grant.world()) ||
               !scope.principal().equals(grant.principal()) || epoch<0 || generation<1 || deadline<400 ||
               grant.width()!=1 || grant.depth()!=1 ||
               !Cells.digest(new cc.contract.Lookup.Body(grant.key(),1,1,"MOVE source",List.of())).equals(pin))
                throw new IllegalArgumentException("movement intent");
        }
        public boolean matches(Context now){
            return !now.preview() && scope.equals(now.scope()) && run.equals(now.run()) && epoch==now.epoch()
                && generation==now.generation() && now.deadline()==deadline &&
                now.budget().equals(new Budget(deadline-400,deadline,120)) && now.tick()>=deadline-400
                && now.tick()<deadline-120;
        }
    }
    record Position(long tick,double x,double y,double z) {
        public Position {
            if(tick<0 || !(Math.abs(x)<=30000001 && Math.abs(y)<=4096 && Math.abs(z)<=30000001))
                throw new IllegalArgumentException("invalid motion sample");
        }
        public double distance(Position other){
            return Math.hypot(Math.hypot(x-other.x,y-other.y),z-other.z);
        }
        public boolean reached(Tasks.Point target){
            return distance(new Position(tick,target.x()+.5,target.y(),target.z()+.5))<=1.25;
        }
    }
    enum Outcome { ARMED, DENIED, ARRIVED, BLOCKED, TIMEOUT, CANCELLED, REVOKED, UNCERTAIN }
    /** workSamples splits work from cleanup. The historical format had no such boundary. */
    record Report(Ticket ticket,Outcome outcome,List<Position> samples,int workSamples,boolean stopped) {
        public Report(Ticket ticket,Outcome outcome,List<Position> samples){
            this(ticket,outcome,samples,-1,false);
        }
        public Report uncertain(){return new Report(ticket,Outcome.UNCERTAIN,samples,workSamples,stopped);}
        public Report {
            Objects.requireNonNull(ticket);Objects.requireNonNull(outcome);
            samples=List.copyOf(samples);
            boolean legacy=workSamples==-1;
            if(legacy && (stopped || samples.size()>41) ||
                !legacy && (workSamples<1 || workSamples>41 || workSamples>samples.size() ||
                    samples.size()-workSamples>20 || !stopped && samples.size()!=workSamples) ||
                (outcome==Outcome.ARMED || outcome==Outcome.DENIED) && !samples.isEmpty())
                throw new IllegalArgumentException("invalid attempt");
            if(!samples.isEmpty()){
                long first=samples.getFirst().tick();
                long workEnd=ticket.deadline()-120;
                if(first<ticket.deadline()-400 || first>=workEnd)
                    throw new IllegalArgumentException("invalid dispatch");
                for(int i=0;i<samples.size();i++){
                    var pos=samples.get(i);
                    if(pos.tick()!=first+i || pos.tick()>(legacy || i<workSamples?workEnd:workEnd+20))
                        throw new IllegalArgumentException("invalid poll");
                    if(!legacy && outcome!=Outcome.UNCERTAIN && i>0 && pos.distance(samples.get(i-1))>1)
                        throw new IllegalArgumentException("unaccounted displacement");
                }
                if(outcome!=Outcome.UNCERTAIN && travel(samples)>32)
                    throw new IllegalArgumentException("travel exceeded");
                if(!legacy && outcome!=Outcome.UNCERTAIN){
                    int n=samples.size();
                    var lastWork=samples.get(workSamples-1);
                    if(!stopped){
                        if(workSamples!=1 || outcome!=Outcome.BLOCKED)
                            throw new IllegalArgumentException("missing stop");
                    }else if(n-workSamples<2 || samples.getLast().distance(samples.get(n-2))!=0 ||
                        samples.getLast().distance(samples.get(n-3))!=0)
                        throw new IllegalArgumentException("unsettled actor");
                    if(outcome==Outcome.ARRIVED && (workSamples<2 || !lastWork.reached(ticket.grant().first())))
                        throw new IllegalArgumentException("late arrival");
                    if(outcome==Outcome.TIMEOUT && lastWork.tick()!=Math.min(first+40,workEnd))
                        throw new IllegalArgumentException("wrong cutoff");
                }
            }
            if(outcome==Outcome.ARRIVED && (samples.size()<2 || travel(samples)<=0 ||
                samples.getFirst().reached(ticket.grant().first()) || !samples.getLast().reached(ticket.grant().first())))
                throw new IllegalArgumentException("unobserved arrival");
        }
        public static double travel(List<Position> path){
            double total=0;
            for(int i=1;i<path.size();i++)total+=path.get(i).distance(path.get(i-1));
            return total;
        }
    }
    /** Owned on the host thread. A refusal to start guarantees no dispatch. */
    interface Navigator {
        Position position(long tick);
        boolean permitted();
        boolean start();
        boolean following();
        boolean stop();
        /** A controlled, exclusive host has no other writers. Shared native hosts must recheck ownership. */
        default boolean isolated(){return true;}
    }
    Optional<Report> advance(long tick,boolean authorized);
    /** Request cancellation and keep observing this attempt until it can settle. */
    Optional<Report> requestStop(long tick);
    Optional<Outcome> stopping();
    /** Shutdown cannot wait for later host observations. Unconfirmed attempts remain fenced. */
    Report cancel(long tick);
}
