package cc.contract;

import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import java.util.*;

/** Read-only task inputs. None of these values is a permit or a publication. */
public final class Lookup {
    private Lookup(){}
    public enum Support { DIRECT, BROAD, ABSENT, UNKNOWN }
    public record Key(Scope scope,UUID actor,String capability){
        public Key { Objects.requireNonNull(scope);Objects.requireNonNull(actor);Objects.requireNonNull(capability); }
    }
    public record Request(Tasks.Read authorized,Stage domain){
        public Request {
            if(!linked(domain,Component.Domain,authorized.context().predecessor(),1))
                throw new IllegalArgumentException("task scope link");
        }
        public Key key(){
            return new Key(authorized.context().scope(),authorized.grant().actor(),authorized.intent().key());
        }
    }
    public static boolean linked(Stage stage,Component owner,UUID predecessor,int sequence){
        return stage.owner()==owner && stage.version()==2 && stage.binding()==Binding.REAL &&
            stage.sequence()==sequence && !stage.previewOnly() && "command".equals(stage.code()) &&
            predecessor.equals(stage.predecessor()) && stage.output()!=null && !predecessor.equals(stage.output());
    }
    public static boolean sameRun(Context now,Context first,int sequence,UUID predecessor){
        return !now.preview() && now.scope().equals(first.scope()) && now.run().equals(first.run()) &&
            now.generation()==first.generation() && now.epoch()==first.epoch() && now.sequence()==sequence &&
            now.predecessor().equals(predecessor) && now.budget().equals(first.budget()) &&
            now.deadline()==first.deadline() && now.tick()>=first.tick() &&
            now.tick()<now.deadline()-now.budget().reserve();
    }
    /** Canonical semantics and exact dependency pins, independent of admission evidence. */
    public record Body(String capability,int ir,int runtime,String program,List<String> dependencies){
        public Body {
            if(!capability.matches("[a-z0-9_.:/-]{1,96}") || ir<1 || runtime<1 || program.isBlank() ||
                program.length()>4096 || dependencies.size()>16)throw new IllegalArgumentException("body bounds");
            dependencies=List.copyOf(dependencies);
            dependencies.forEach(Lookup::pin);
        }
    }
    private static void pin(String hash){
        if(!hash.matches("[0-9a-f]{64}"))throw new IllegalArgumentException("invalid pin");
    }
    /** Admission metadata is supplied only by the authoritative read side. */
    public record Entry(String hash,Body body,UUID decision,long revision,boolean quarantined,
                        boolean eligible,boolean permitted,boolean ready){
        public Entry {
            pin(hash);Objects.requireNonNull(decision);Objects.requireNonNull(body);
            if(revision<1)throw new IllegalArgumentException("admission revision");
        }
    }
    /** One exact bounded read. A partial projection must retain its limiting reason. */
    public record Page(Key key,long revision,int expected,List<Entry> roots,Map<String,Entry> bodies,Reason fault){
        public Page {
            Objects.requireNonNull(key);Objects.requireNonNull(fault);
            if(revision<0 || expected<0 || roots.size()>16 || bodies.size()>256)
                throw new IllegalArgumentException("lookup bounds");
            roots=List.copyOf(roots);bodies=Map.copyOf(bodies);
        }
        public static Page failed(Key key,long revision,Reason reason){
            if(reason==Reason.NONE)throw new IllegalArgumentException("failure reason");
            return new Page(key,revision,0,List.of(),Map.of(),reason);
        }
    }
    public record Candidate(String pin,UUID admission,Reason reason){
        public Candidate { Lookup.pin(pin);Objects.requireNonNull(admission);Objects.requireNonNull(reason); }
    }
    public record View(Request request,Context context,long revision,Reason fault,List<Candidate> candidates){
        public View {
            if(!sameRun(context,request.authorized().context(),2,request.domain().output()) ||
                revision<0 || candidates.size()>16 || fault!=Reason.NONE && !candidates.isEmpty())
                throw new IllegalArgumentException("inventory fence");
            Objects.requireNonNull(fault);candidates=List.copyOf(candidates);
        }
    }
    /** Root attaches a fresh observation after lookup. Resolver never reads a port. */
    public record Input(View view,Stage knowledge,long currentRevision,boolean authorized,Support support,
                        Optional<Tasks.Observation> observation){
        public Input {
            Objects.requireNonNull(support);Objects.requireNonNull(observation);
            if(!linked(knowledge,Component.Knowledge,view.request().domain().output(),2))
                throw new IllegalArgumentException("lookup link");
        }
    }
    public record Decision(Input input,Route route,Reason reason,Optional<Candidate> selected){
        public Decision {
            Objects.requireNonNull(route);Objects.requireNonNull(reason);
            if((route==Route.RESOLVED)!=selected.isPresent() || selected.isPresent() &&
                (selected.get().reason()!=Reason.NONE || !input.view().candidates().contains(selected.get())))
                throw new IllegalArgumentException("unsupported selection");
        }
    }
}
