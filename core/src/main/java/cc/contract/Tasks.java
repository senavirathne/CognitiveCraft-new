package cc.contract;

import java.util.*;
import cc.contract.Types.*;

/** Typed read-only bindings. No record in this namespace is an effect permit. */
public final class Tasks {
    private Tasks(){}
    public record Point(int x,int y,int z) {
        public Point {
            if(Math.abs((long)x)>30_000_000 || Math.abs((long)z)>30_000_000 || Math.abs((long)y)>2048)
                throw new IllegalArgumentException("position");
        }
    }
    public record Grant(UUID world,UUID principal,UUID actor,String dimension,String key,
                        String crop,String item,String source,Point first,int width,int depth,
                        String destination,Point target) {
        public Grant {
            Objects.requireNonNull(world);Objects.requireNonNull(principal);Objects.requireNonNull(actor);
            Objects.requireNonNull(first);Objects.requireNonNull(target);
            for(String id:List.of(key,dimension,crop,item,source,destination))
                if(!id.matches("[a-z0-9_.:/-]{1,96}"))throw new IllegalArgumentException("task reference");
            if(width<1 || depth<1 || width>64 || depth>64 || width*depth>64)
                throw new IllegalArgumentException("area");
        }
        public boolean matches(Scope scope,UUID citizen,Intent intent){
            return scope.mode()==Mode.PRODUCTION && world.equals(scope.world()) &&
                principal.equals(scope.principal()) && actor.equals(citizen) && key.equals(intent.key()) &&
                source.equals(intent.arguments().get("source")) && destination.equals(intent.arguments().get("destination"));
        }
    }
    public interface Directory {
        boolean registered(String key);
        Optional<Grant> lookup(Scope scope,Intent intent);
    }
    public static boolean request(Intent intent){
        return !intent.simulated() && intent.form()==Form.COMMAND && intent.purpose()==Action.REQUEST
            && Set.of("work","teach").contains(intent.operation());
    }
    public static boolean parameters(Intent intent){
        return request(intent) && intent.arguments().keySet().equals(Set.of("quantity","source","destination"))
            && intent.arguments().get("quantity").matches("[1-8]")
            && intent.arguments().get("source").matches("[a-z0-9_.:/-]{1,96}")
            && intent.arguments().get("destination").matches("[a-z0-9_.:/-]{1,96}");
    }
    public record Read(Context context,PrincipalSource subject,Intent intent,Grant grant) {
        public Read {
            if(context.preview() || subject.host()!=Host.SERVER || subject.epoch()!=context.epoch() ||
               !subject.world().equals(context.scope().world()) || !subject.principal().equals(context.scope().principal()) ||
               !parameters(intent) || !grant.matches(context.scope(),grant.actor(),intent) ||
               context.tick()<context.budget().start() || context.tick()>=context.deadline()-context.budget().reserve() ||
               context.deadline()!=context.budget().deadline() || context.generation()<1 || context.sequence()!=1)
                throw new IllegalArgumentException("invalid task read");
            Objects.requireNonNull(context.run());Objects.requireNonNull(context.predecessor());
        }
        public int quantity(){return Integer.parseInt(intent.arguments().get("quantity"));}
    }
    public enum Blocker { ACCESS, ACTOR, TARGET, REACH }
    public sealed interface Observation permits Blocked,Facts,Clearance { Read request(); }
    /** Permission to resolve a read method. Contains no inferred native facts. */
    public record Clearance(Read request,Cells.Policy policy) implements Observation {
        public Clearance {Objects.requireNonNull(request);Objects.requireNonNull(policy);}
    }
    public record Blocked(Read request,Blocker blocker) implements Observation {
        public Blocked {Objects.requireNonNull(request);Objects.requireNonNull(blocker);}
    }
    /** Single-turn observation. Revision is the native game tick, never a reusable capability. */
    public record Facts(Read request,long revision,long tick,int mature,int space,int carrying,
                        int nearestSquared,int destinationSquared) implements Observation {
        public Facts {
            if(revision<0 || tick!=request.context().tick() || mature<0 ||
               mature>request.grant().width()*request.grant().depth() ||
               space<0 || carrying<0 || nearestSquared<0 || destinationSquared<0)
                throw new IllegalArgumentException("invalid native facts");
        }
    }
}
