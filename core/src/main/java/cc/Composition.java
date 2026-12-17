package cc;

import java.nio.file.Path;
import java.util.*;
import cc.contract.Ports.*;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import cc.platform.Lifecycle;
import cc.adapter.FileStore;
import static cc.contract.Types.Component.*;

public final class Composition {
    private static final UUID SAMPLE=new UUID(0,0);
    private Composition(){}
    public static Storage files(Path path){return new FileStore(path);}
    public static void validate(Mode mode,List<String> bindings){
        Objects.requireNonNull(mode);
        Set<String> required=new HashSet<>();
        for(Component c:Component.values())required.add(c+":"+(mode==Mode.SIMULATION?"SIMULATED":"UNAVAILABLE"));
        if(bindings.size()!=required.size()||!required.equals(Set.copyOf(bindings)))
            throw new IllegalArgumentException("invalid binding graph");
    }
    public static App bind(UUID world,Host host,Mode mode,int ticks,Player player,Storage storage){
        if(ticks<1||ticks>20)throw new IllegalArgumentException("invalid delay");
        return new Root(world,host,mode,ticks,player,storage,new Graph(mode));
    }
    public static Intent exampleIntent(){return new Intent(Form.COMMAND,"work","sample",Map.of(),true);}
    public static Scoped exampleScope(){return new Scoped(exampleIntent(),SAMPLE,SAMPLE,false,0,true);}
    public static Inventory exampleInventory(){return new Inventory(exampleScope(),true,"preview",List.of(),false,false,true);}
    public static Resolution resolution(Route route){return new Resolution(exampleInventory(),route,List.of(),Optional.empty(),0,true);}
    public static Assignment assignment(){return new Assignment(SAMPLE,SAMPLE,List.of(),0,0,0,true,true);}
    public abstract static class Response {
        private final Component owner;
        private final Binding binding;
        protected Response(Component owner,Binding binding){this.owner=owner;this.binding=binding;}
        protected <T> Step<T> answer(Context c,T payload){
            Stage stage=new Stage(owner,binding,c.sequence(),binding==Binding.SIMULATED?"preview":"unsupported",
                UUID.randomUUID(),c.predecessor(),UUID.randomUUID(),1,c.tick()-c.budget().start(),c.preview());
            if(binding==Binding.UNAVAILABLE)
                return new Halt<>(new Failure(Route.UNSUPPORTED_RUNTIME,Reason.UNSUPPORTED_RUNTIME,Lifecycle.NONE),stage);
            return new Ready<>(Objects.requireNonNull(payload),stage);
        }
    }
    public abstract static class Immediate extends Response {
        protected Immediate(Component owner,Binding binding){super(owner,binding);}
        public <T> Step<T> pollWork(Context c,Handle<T> h){throw new IllegalStateException("unknown handle");}
        public <T> Step<T> stop(CleanupToken t,Handle<T> h){throw new IllegalStateException("unknown handle");}
        public <T> Step<T> pollCleanup(CleanupToken t,Handle<T> h){throw new IllegalStateException("unknown handle");}
    }
    static final class Graph {
        private final EnumMap<Component,Response> ports=new EnumMap<>(Component.class);
        Graph(Mode mode){
            boolean sim=mode==Mode.SIMULATION;
            ports.put(Domain,sim?new cc.domain.Simulated():new cc.domain.Unavailable());
            ports.put(Understanding,sim?new cc.understanding.Simulated():new cc.understanding.Unavailable());
            ports.put(Knowledge,sim?new cc.knowledge.Simulated():new cc.knowledge.Unavailable());
            ports.put(Resolver,sim?new cc.resolver.Simulated():new cc.resolver.Unavailable());
            ports.put(Research,sim?new cc.research.Simulated():new cc.research.Unavailable());
            ports.put(Coordination,sim?new cc.coordination.Simulated():new cc.coordination.Unavailable());
            ports.put(Execution,sim?new cc.execution.Simulated():new cc.execution.Unavailable());
            validate(mode,ports.entrySet().stream().map(e->e.getKey()+":"+e.getValue().binding).toList());
        }
        Step<?> invoke(Component component,Context c,Object input){
            Response port=ports.get(component);
            if(port.binding!=Binding.SIMULATED && (c.preview() || input instanceof Value v && v.simulated()))
                throw new IllegalStateException("simulated input");
            return switch(component){
                case Understanding -> ((cc.understanding.Understanding)port).interpret(c,(Envelope)input);
                case Domain -> ((cc.domain.Domain)port).scope(c,(Intent)input);
                case Knowledge -> ((cc.knowledge.Knowledge)port).lookup(c,(Scoped)input);
                case Resolver -> ((cc.resolver.Resolver)port).resolve(c,(Inventory)input);
                case Research -> ((cc.research.Research)port).evaluate(c,c.preview()?resolution(Route.MISSING_IMPLEMENTATION):(Resolution)input);
                case Coordination -> ((cc.coordination.Coordination)port).assign(c,c.preview()?resolution(Route.RESOLVED):(Resolution)input);
                case Execution -> ((cc.execution.Execution)port).execute(c,c.preview()?assignment():(Assignment)input);
            };
        }
    }
}
