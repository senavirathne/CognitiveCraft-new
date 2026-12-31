package cc.adapter;

import cc.contract.Tasks.*;
import cc.contract.Cells;
import cc.contract.Types.*;
import cc.research.generationrequest.Contract.Format;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Read-only operator configuration. Loaded on the existing file worker at world open.
 * An invalid or ambiguous file disables all grants, without blocking unrelated commands. */
final class TaskDirectory implements Directory {
    private record Address(UUID principal,String key,String source,String destination){}
    private final Map<Address,Grant> grants;
    private final Set<String> keys;
    static final TaskDirectory EMPTY = new TaskDirectory(Map.of(), Map.of(), Set.of(), Map.of());
    private final Map<Grant,Cells.Policy> policies;
    private final Set<Grant> nativeDeliveries;
    private record LearningTrial(int quantity, Format format) {}
    private final Map<Grant,LearningTrial> learningTrials;
    Optional<Cells.Policy> policy(Grant grant){return Optional.ofNullable(policies.get(grant));}
    boolean supportsTwoCellDelivery(Grant grant){return nativeDeliveries.contains(grant);}

    boolean permitsLearning(Grant grant) {
        return learningTrials.containsKey(grant);
    }

    boolean permitsLearningTrial(Grant grant, int quantity) {
        var trial = learningTrials.get(grant);
        return trial != null && trial.quantity() == quantity;
    }

    Optional<Format> learningFormat(Grant grant) {
        return Optional.ofNullable(learningTrials.get(grant)).map(LearningTrial::format);
    }

    private TaskDirectory(Map<Address,Grant> rows, Map<Grant,Cells.Policy> rules, Set<Grant> deliveries,
                          Map<Grant,LearningTrial> learningTrials) {
        this.learningTrials = Map.copyOf(learningTrials);
        policies=Map.copyOf(rules);
        nativeDeliveries=Set.copyOf(deliveries);
        grants=Map.copyOf(rows);
        var names=new HashSet<String>();
        for(var row:rows.values())names.add(row.key());
        keys=Set.copyOf(names);
    }
    public boolean registered(String key){return keys.contains(key);}
    public Optional<Grant> lookup(Scope scope,Intent intent){
        if(scope.mode()!=Mode.PRODUCTION)return Optional.empty();
        var g=grants.get(new Address(scope.principal(),intent.key(),
            intent.arguments().get("source"),intent.arguments().get("destination")));
        return g!=null && g.world().equals(scope.world())?Optional.of(g):Optional.empty();
    }
    static TaskDirectory load(Path file,UUID world){
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))return EMPTY;
        try(var stream=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)){
            var data=stream.readNBytes(65537);
            if(data.length>65536)return EMPTY;
            var entries=new HashMap<Address,Grant>();
            var rules=new HashMap<Grant,Cells.Policy>();
            var kinds=new HashMap<String,String>();
            var deliveries=new HashSet<Grant>();
            var learningTrials = new HashMap<Grant,LearningTrial>();
            var lines=new String(data,StandardCharsets.US_ASCII).lines().iterator();
            while(lines.hasNext()){
                var v=lines.next().split(" ",-1);
                boolean move=v[0].equals("v3");
                boolean harvest=v[0].equals("v4");
                boolean pickup=v[0].equals("v5");
                boolean inventory=v[0].equals("v6");
                boolean deposit=v[0].equals("v7");
                boolean nativeDelivery=v[0].equals("v9");
                boolean sharedTrial = v[0].equals("v12");
                boolean routeTrial = v[0].equals("v13");
                boolean quantityTrial = v[0].equals("v11") || sharedTrial || routeTrial;
                var format = routeTrial ? Format.SINGLE_RETURN : sharedTrial ? Format.SHARED_TRIP : Format.SEQUENTIAL;
                String profile = switch (format) {
                    case SEQUENTIAL -> "wheat-delivery-v1";
                    case SHARED_TRIP -> "wheat-delivery-v2";
                    case SINGLE_RETURN -> "wheat-delivery-v3";
                };
                boolean learning = quantityTrial || v[0].equals("v10");
                boolean boundedDelivery=nativeDelivery || v[0].equals("v8");
                boolean transfers=deposit || boundedDelivery;
                boolean cell=move || harvest || pickup || inventory || transfers || v[0].equals("v2");
                boolean validShape = v[0].equals("v1") && v.length == 18
                    || cell && v.length >= 19 && v.length <= 23
                    || learning && (quantityTrial ? v.length == 20 && v[19].matches("[1-8]") : v.length == 19)
                        && v[18].equals(profile)
                        && (!sharedTrial || v[19].equals("2"));
                if (!validShape || !v[1].equals(world.toString())) return EMPTY;
                var grant=new Grant(world,UUID.fromString(v[2]),UUID.fromString(v[3]),v[4],v[5],v[6],v[7],v[8],
                    point(v,9),Integer.parseInt(v[12]),Integer.parseInt(v[13]),v[14],point(v,15));
                if(!v[2].equals(grant.principal().toString()) || !v[3].equals(grant.actor().toString()))return EMPTY;
                if(!kinds.computeIfAbsent(grant.key(),id->v[0]).equals(v[0]))return EMPTY;
                if((move || harvest) && (v.length!=20 || grant.width()!=1 || grant.depth()!=1))return EMPTY;
                if(pickup && (v.length!=21 || grant.width()!=1 || grant.depth()!=1))return EMPTY;
                if(inventory && v.length!=20)return EMPTY;
                if(deposit && (v.length!=22 || grant.width()!=1 || grant.depth()!=1))return EMPTY;
                if(boundedDelivery && (v.length!=23 || grant.width()*grant.depth()<2 || Cells.inside(grant,grant.target())))
                    return EMPTY;
                if(nativeDelivery && grant.width()*grant.depth()!=2)return EMPTY;
                if((harvest || pickup || deposit) && grant.first().equals(grant.target()))return EMPTY;
                if(cell){
                    var proposal=v.length==19?Optional.<Cells.Program>empty():Optional.of(
                        new cc.research.irvalidation.Real().validate(grant.key(),v[18],Arrays.asList(v).subList(19,v.length)));
                    if(move!=proposal.map(Cells.Program::movesSource).orElse(false) ||
                       (pickup || transfers)!=proposal.map(Cells.Program::collectsSource).orElse(false) ||
                       transfers!=proposal.map(Cells.Program::depositsAtTarget).orElse(false) ||
                       boundedDelivery!=proposal.map(Cells.Program::repeatsDelivery).orElse(false) ||
                       harvest!=proposal.map(Cells.Program::harvestsSource).orElse(false) ||
                       inventory!=proposal.map(Cells.Program::readsInventory).orElse(false))return EMPTY;
                    rules.put(grant,new Cells.Policy(v[18],proposal));
                }
                var key=new Address(grant.principal(),grant.key(),grant.source(),grant.destination());
                if(entries.putIfAbsent(key,grant)!=null)return EMPTY;
                if(nativeDelivery)deliveries.add(grant);
                if (learning) {
                    if (!grant.item().equals(grant.crop())
                        || Cells.inside(grant, grant.target())) return EMPTY;
                    int trialQuantity = quantityTrial ? Integer.parseInt(v[19]) : 2;
                    if (quantityTrial && trialQuantity > grant.width() * grant.depth()) return EMPTY;
                    learningTrials.put(grant, new LearningTrial(trialQuantity, format));
                }
            }
            return new TaskDirectory(entries, rules, deliveries, learningTrials);
        }catch(IOException|IllegalArgumentException invalid){return EMPTY;}
    }
    private static Point point(String[] v,int i){
        return new Point(Integer.parseInt(v[i]),Integer.parseInt(v[i+1]),Integer.parseInt(v[i+2]));
    }
}
