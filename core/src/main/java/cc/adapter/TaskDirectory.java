package cc.adapter;

import cc.contract.Tasks.*;
import cc.contract.Types.*;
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
    static final TaskDirectory EMPTY=new TaskDirectory(Map.of());

    private TaskDirectory(Map<Address,Grant> rows){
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
            var lines=new String(data,StandardCharsets.US_ASCII).lines().iterator();
            while(lines.hasNext()){
                var v=lines.next().split(" ",-1);
                if(v.length!=18 || !v[0].equals("v1") || !v[1].equals(world.toString()))return EMPTY;
                var grant=new Grant(world,UUID.fromString(v[2]),UUID.fromString(v[3]),v[4],v[5],v[6],v[7],v[8],
                    point(v,9),Integer.parseInt(v[12]),Integer.parseInt(v[13]),v[14],point(v,15));
                if(!v[2].equals(grant.principal().toString()) || !v[3].equals(grant.actor().toString()))return EMPTY;
                var key=new Address(grant.principal(),grant.key(),grant.source(),grant.destination());
                if(entries.putIfAbsent(key,grant)!=null)return EMPTY;
            }
            return new TaskDirectory(entries);
        }catch(IOException|IllegalArgumentException invalid){return EMPTY;}
    }
    private static Point point(String[] v,int i){
        return new Point(Integer.parseInt(v[i]),Integer.parseInt(v[i+1]),Integer.parseInt(v[i+2]));
    }
}
