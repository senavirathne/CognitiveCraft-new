package cc.fixtures;
import java.util.*;
import java.lang.reflect.Proxy;
import static org.junit.jupiter.api.Assertions.*;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;

public final class FullFakes {
    public static void verify(List<String> wanted,List<Stage> stages,Binding binding){
        if(stages.size()!=wanted.size())throw new IllegalArgumentException("size");
        Set<UUID> links=new HashSet<>();
        for(int i=0;i<wanted.size();i++){
            Stage s=stages.get(i);
            if(!s.owner().name().equals(wanted.get(i)) || s.binding()!=binding || s.output()==null || !links.add(s.output())
                || s.sequence()!=i+1 || s.version()!=1 || s.predecessor()==null
                || i>0 && !s.predecessor().equals(stages.get(i-1).output()))throw new IllegalArgumentException("chain");
            String edge=i==0?"":wanted.get(i-1)+"/"+wanted.get(i);
            boolean preview=Set.of("Resolver/Research","Research/Execution","Research/Coordination","Knowledge/Coordination").contains(edge);
            if(s.previewOnly()!=preview)throw new IllegalArgumentException("preview");
        }
    }
    public static final Effects NONE = new Effects(Certainty.UNTOUCHED,0,0,List.of());
    public final List<Component> calls = new ArrayList<>();
    public final List<Context> contexts = new ArrayList<>();
    public final List<Object> consumed = new ArrayList<>();
    public final List<Stage> emitted = new ArrayList<>();
    public final List<Value> produced = new ArrayList<>();
    public Component haltAt, waitAt;
    public Failure failure = new Failure(End.BLOCKED,Reason.RESOURCE_MISSING,NONE);
    public boolean dropCleanup, staleHandle, corruptLink;
    public int stops, polls, cleanupPolls;
    public CleanupToken cleanup;
    private Stage pending;
    private Handle<?> handle;

    public static Class<?> port(Component owner) throws ClassNotFoundException {
        return Class.forName("cc."+owner.name().toLowerCase(Locale.ROOT)+"."+owner);
    }
    public Map<Component,Object> ports() throws ClassNotFoundException {
        var map = new EnumMap<Component,Object>(Component.class);
        for(var owner: Component.values()){
            var type=port(owner);
            map.put(owner,Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},
                (proxy,method,args)->invoke(owner,method.getName(),args[0],args[1])));
        }
        return map;
    }
    public static Value example(Component owner,UUID id){
        Intent intent=new Intent(Form.COMMAND,"work","opaque",Map.of(),true);
        Scoped scoped=new Scoped(intent,id,id,false,0,true);
        Inventory inv=new Inventory(scoped,true,"preview",List.of(),false,false,true);
        return switch(owner){
            case Understanding -> intent;
            case Domain -> scoped;
            case Knowledge -> inv;
            case Resolver -> new Resolution(inv,Route.RESOLVED,List.of(),Optional.empty(),0,true);
            case Research -> new Assessment(id,id,0,false,true);
            case Coordination -> new Assignment(id,id,List.of(),0,0,0,true,true);
            case Execution -> new Progress(0,0,Phase.ACTIVE,NONE,0,Reason.NONE,true);
        };
    }
    private Step<?> invoke(Component owner,String method,Object token,Object input){
        if(token instanceof CleanupToken t){
            assertEquals(handle,input);
            if(method.equals("stop")){
                assertEquals(1,++stops);
                cleanup=t;
                return new Waiting<>(handle,0,pending);
            }
            assertEquals("pollCleanup",method);
            assertEquals(cleanup,t);
            cleanupPolls++;
            if(dropCleanup)return new Waiting<>(handle,0,pending);
            return new Halt<>(failure,pending);
        }
        Context c=(Context)token;
        if(method.equals("pollWork")){
            polls++;
            assertEquals(handle,input);
            assertEquals(0,stops);
            return new Waiting<>(handle,c.tick()+1,pending);
        }
        calls.add(owner);
        contexts.add(c);
        consumed.add(input);
        UUID output=UUID.randomUUID();
        Stage stage=new Stage(owner,Binding.SIMULATED,c.sequence(),"preview",UUID.randomUUID(),
            corruptLink?UUID.randomUUID():c.predecessor(),output,1,c.tick()-c.budget().start(),c.preview());
        emitted.add(stage);
        if(owner==haltAt)return new Halt<>(failure,stage);
        if(owner==waitAt){
            pending=stage;
            handle=new Handle<>(owner,c.sequence(),c.generation()+(staleHandle?1:0));
            return new Waiting<>(handle,c.tick()+1,stage);
        }
        var value=example(owner,output);
        produced.add(value);
        return new Ready<>(value,stage);
    }
    public static void checkPayload(Object prior,Object received,boolean preview){
        if(!preview && prior!=received)throw new IllegalArgumentException("discarded payload");
        if(preview && (prior==received || !(received instanceof Value v) || !v.simulated()))
            throw new IllegalArgumentException("missing preview");
    }
    public void checkChain(Status result) {
        assertEquals(emitted,result.stages());
        assertEquals(result.stages().size(),calls.size());
        verify(calls.stream().map(Enum::name).toList(),result.stages(),Binding.SIMULATED);
        for(int i=0;i<calls.size();i++){
            Stage stage=result.stages().get(i);
            Context c=contexts.get(i);
            assertEquals(result.run(),c.run());
            assertEquals(calls.get(i),stage.owner());
            assertEquals(contexts.getFirst().budget(),c.budget());
            assertEquals(c.budget().deadline(),c.deadline());
            assertEquals(i==0?result.trace():result.stages().get(i-1).output(),c.predecessor());
            assertEquals(c.predecessor(),stage.predecessor());
            if(stage.previewOnly()){
                if(stage.owner()==Component.Execution){
                    var inert=assertInstanceOf(Assignment.class,consumed.get(i));
                    assertEquals(0,inert.allowance());
                    assertTrue(inert.closure().isEmpty());
                }else{
                    var demo=assertInstanceOf(Resolution.class,consumed.get(i));
                    assertEquals(stage.owner()==Component.Research?Route.MISSING_IMPLEMENTATION:Route.RESOLVED,demo.route());
                    assertTrue(demo.pin().isEmpty());
                }
            }
            if(i>0)checkPayload(produced.get(i-1),consumed.get(i),stage.previewOnly());
        }
    }
}
