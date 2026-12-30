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
    record Report(Ticket ticket,Outcome outcome,List<Position> samples) {
        public Report {
            Objects.requireNonNull(ticket);Objects.requireNonNull(outcome);
            samples=List.copyOf(samples);
            if(samples.size()>41 || (outcome==Outcome.ARMED || outcome==Outcome.DENIED) && !samples.isEmpty())
                throw new IllegalArgumentException("invalid attempt");
            if(!samples.isEmpty()){
                long tick=samples.getFirst().tick();
                if(tick<ticket.deadline()-400 || tick>=ticket.deadline()-120)
                    throw new IllegalArgumentException("invalid dispatch");
                for(var pos:samples)if(pos.tick()!=tick++ || pos.tick()>ticket.deadline()-120)
                    throw new IllegalArgumentException("invalid poll");
                if(outcome!=Outcome.UNCERTAIN && travel(samples)>32)
                    throw new IllegalArgumentException("travel exceeded");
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
    }
    Optional<Report> advance(long tick,boolean authorized);
    Report cancel(long tick);
}
