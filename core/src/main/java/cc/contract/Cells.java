package cc.contract;

import cc.contract.Types.*;
import cc.contract.Lookup.*;
import java.util.*;
import java.io.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Pure values for one read. No host object, executable text or effect capability is persisted. */
public final class Cells {
    private Cells(){}
    public record Policy(String pin,Optional<Program> proposal) {
        public Policy {
            if(!pin.matches("[0-9a-f]{64}") || proposal.isPresent() && !proposal.get().pin().equals(pin))
                throw new IllegalArgumentException("method pin");
        }
    }
    // A linear typed closure. Each call has exactly one child and the same target parameter.
    public record Program(String pin,List<Body> bodies){
        public Program {
            bodies=List.copyOf(bodies);
            if(bodies.isEmpty() || bodies.size()>4)throw new IllegalArgumentException("closure depth");
            boolean collection=bodies.size()==2 && bodies.getFirst().program().equals("HARVEST source") &&
                bodies.getLast().program().equals("PICKUP yield");
            boolean deposit=bodies.size()==3 && bodies.getFirst().program().equals("HARVEST source") &&
                bodies.get(1).program().equals("PICKUP yield") &&
                bodies.getLast().program().equals("DEPOSIT destination");
            boolean boundedDelivery=bodies.size()==4 &&
                bodies.getFirst().program().equals("REPEAT quantity") &&
                bodies.get(1).program().equals("HARVEST source") &&
                bodies.get(2).program().equals("PICKUP yield") &&
                bodies.getLast().program().equals("DEPOSIT destination");
            boolean physicalChain=collection || deposit || boundedDelivery;
            String expected=pin;
            var seen=new HashSet<String>();
            for(var body:bodies){
                if(!seen.add(expected) || !body.capability().equals(bodies.getFirst().capability()) ||
                    body.ir()!=1 || body.runtime()!=1 || !digest(body).equals(expected))
                    throw new IllegalArgumentException("unbound body");
                if(physicalChain && body!=bodies.getLast() && body.dependencies().size()==1)
                    expected=body.dependencies().getFirst();
                else if(physicalChain && body==bodies.getLast() && body.dependencies().isEmpty())expected=null;
                else if(body.dependencies().isEmpty() && body.program().equals("READ target"))expected=null;
                else if(bodies.size()==1 && body.dependencies().isEmpty() && Set.of("SELECT source","MOVE source","HARVEST source","READ inventory").contains(body.program()))expected=null;
                else if(body.dependencies().size()==1 && body.program().equals("CALL target"))
                    expected=body.dependencies().getFirst();
                else throw new IllegalArgumentException("unknown instruction");
            }
            if(expected!=null)throw new IllegalArgumentException("missing dependency");
        }
        public static String collectionPin(String key){
            var pickup=new Body(key,1,1,"PICKUP yield",List.of());
            return digest(new Body(key,1,1,"HARVEST source",List.of(digest(pickup))));
        }
        public static String depositPin(String key){
            var deposit=new Body(key,1,1,"DEPOSIT destination",List.of());
            var pickup=new Body(key,1,1,"PICKUP yield",List.of(digest(deposit)));
            return digest(new Body(key,1,1,"HARVEST source",List.of(digest(pickup))));
        }
        public boolean repeatsDelivery(){return bodies.getFirst().program().equals("REPEAT quantity");}
        public boolean acceptsQuantity(Tasks.Read request){
            int quantity=request.quantity();
            if(!repeatsDelivery())return quantity==1;
            var grant=request.grant();
            return quantity>=2 && quantity<=grant.width()*grant.depth() && !inside(grant,grant.target());
        }
        public boolean depositsAtTarget(){return bodies.getLast().program().equals("DEPOSIT destination");}
        public boolean collectsSource(){return bodies.getLast().program().equals("PICKUP yield") || depositsAtTarget();}
        public boolean harvestsSource(){return bodies.getLast().program().equals("HARVEST source");}
        public boolean movesSource(){return bodies.getLast().program().equals("MOVE source");}
        public boolean selectsSource(){return bodies.getLast().program().equals("SELECT source");}
        public boolean readsInventory(){return bodies.getLast().program().equals("READ inventory");}
        public String capability(){return bodies.getFirst().capability();}
    }
    public static void canonical(DataOutputStream out,Body body)throws IOException{
        out.writeUTF(body.capability());out.writeInt(body.ir());out.writeInt(body.runtime());
        out.writeUTF(body.program());out.writeInt(body.dependencies().size());
        for(String dep:body.dependencies())out.writeUTF(dep);
    }
    public static String digest(Body body){
        try{
            var bytes=new ByteArrayOutputStream();
            try(var out=new DataOutputStream(bytes)){canonical(out,body);}
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
        }catch(IOException|NoSuchAlgorithmException invalid){throw new IllegalStateException(invalid);}
    }
    public record State(String block,SortedMap<String,String> properties){
        public State {
            if(!block.matches("[a-z0-9_.-]{1,96}:[a-z0-9_./-]{1,96}") || properties.size()>32)
                throw new IllegalArgumentException("block identity");
            var sorted=new TreeMap<String,String>();
            properties.forEach((k,v)->{
                if(!k.matches("[a-z0-9_]{1,64}") || !v.matches("[a-z0-9_.-]{1,64}"))
                    throw new IllegalArgumentException("property");
                sorted.put(k,v);
            });
            properties=Collections.unmodifiableSortedMap(sorted);
        }
        public String display(){
            var result=new StringJoiner(",",block+"[","]");
            properties.forEach((k,v)->result.add(k+"="+v));
            return result.toString();
        }
    }
    public static boolean inside(Tasks.Grant grant,Tasks.Point point){
        var corner=grant.first();
        return point.y()==corner.y() && point.x()>=corner.x() && point.x()-corner.x()<grant.width()
            && point.z()>=corner.z() && point.z()-corner.z()<grant.depth();
    }
    public record Sample(Tasks.Read read,long revision,String dimension,Tasks.Point point,State state,boolean source){
        public Sample(Tasks.Read read,long revision,String dimension,Tasks.Point point,State state){
            this(read,revision,dimension,point,state,false);
        }
        public Sample {
            if(revision<0 || !read.grant().dimension().equals(dimension) ||
               (source ? !inside(read.grant(),point) || !read.grant().crop().equals(state.block())
                       : !read.grant().target().equals(point)))
                throw new IllegalArgumentException("wrong observation");
            Objects.requireNonNull(state);
        }
    }
    public record Plan(Request request,Program program,long expected,UUID decision,boolean trial){
        public Plan {
            if(expected<0 || !request.key().capability().equals(program.capability()) ||
               !program.acceptsQuantity(request.authorized()) || program.repeatsDelivery() && !trial ||
               trial!=request.authorized().context().run().equals(decision) ||
               trial && !"teach".equals(request.authorized().intent().operation()))
                throw new IllegalArgumentException("observation plan");
            Objects.requireNonNull(decision);
        }
    }
    public record Claim(Plan plan,Context context) {}
    public record Proof(Claim claim,Sample observed,Sample witness) {}
    /** The decision identifier is the original trial run. Reuse always has a new run and sample. */
    public record Result(Key key,Program program,long expected,UUID decision,UUID run,long epoch,long generation,
                         long tick,long deadline,String dimension,Tasks.Point point,long revision,State observed,State witness){
        public Result {
            Objects.requireNonNull(decision);Objects.requireNonNull(run);Objects.requireNonNull(point);
            if(program.movesSource() || program.harvestsSource() || program.collectsSource() || program.readsInventory() || !program.capability().equals(key.capability()) || key.scope().mode()!=Mode.PRODUCTION ||
                !dimension.matches("[a-z0-9_.:/-]{1,96}") || expected<0 || epoch<0 || generation<1 ||
                tick<0 || deadline<=tick || deadline-tick<=120 || deadline-tick>400 ||
                revision<0 || !observed.equals(witness))throw new IllegalArgumentException("invalid evidence");
        }
        public boolean trial(){return run.equals(decision);}
    }
    public record Index(long revision,Map<Key,Result> methods){
        public Index {
            methods=Map.copyOf(methods);
            if(revision!=methods.size())throw new IllegalArgumentException("inventory coverage");
        }
    }
}
