package cc.knowledge.compatibilitycheck;

import cc.contract.Lookup.*;
import cc.contract.Outcomes.Reason;
import java.io.*;
import java.security.*;
import java.util.*;

public final class Real implements Contract {
    /** Length-prefixed canonical fields. Dependency order is semantically significant. */
    public static String digest(Body body){
        try{
            var bytes=new ByteArrayOutputStream();
            try(var out=new DataOutputStream(bytes)){
                out.writeUTF(body.capability());out.writeInt(body.ir());out.writeInt(body.runtime());
                out.writeUTF(body.program());out.writeInt(body.dependencies().size());
                for(var pin:body.dependencies())out.writeUTF(pin);
            }
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
        }catch(IOException|NoSuchAlgorithmException invalid){throw new IllegalStateException(invalid);}
    }
    private static final class Closure {
        final Map<String,Integer> depth=new HashMap<>();
        final Set<String> active=new HashSet<>();
        boolean quarantined,knowledgeRequired,denied,blocked;
        boolean visit(Entry entry,Page page,int level,int runtime){
            if(level>4 || entry==null || entry.revision()>page.revision())return false;
            String hash=entry.hash();
            if(active.contains(hash))return false;
            if(depth.getOrDefault(hash,0)>=level)return true;
            depth.put(hash,level);
            var body=entry.body();
            if(depth.size()>16 || body.ir()!=1 || body.runtime()!=runtime || !digest(body).equals(hash))return false;
            quarantined|=entry.quarantined();
            knowledgeRequired|=!entry.eligible();
            denied|=!entry.permitted();
            blocked|=!entry.ready();
            active.add(hash);
            for(var pin:body.dependencies()){
                var child=page.bodies().get(pin);
                if(child==null || !pin.equals(child.hash()) || !visit(child,page,level+1,runtime))return false;
            }
            active.remove(hash);
            return true;
        }
    }
    public Candidate check(Entry entry,Page page){
        return check(entry,page,1);
    }
    public Candidate check(Entry entry,Page page,int runtime){
        var graph=new Closure();
        var reason=!graph.visit(entry,page,1,runtime)?Reason.DEPENDENCY_INCOMPATIBLE:
            graph.quarantined?Reason.ARTIFACT_QUARANTINED:
            graph.blocked?Reason.RESOURCE_MISSING:
            graph.knowledgeRequired?Reason.KNOWLEDGE_REQUIRED:
            graph.denied?Reason.AUTHORITY_DENIED:Reason.NONE;
        return new Candidate(entry.hash(),entry.decision(),reason);
    }
}
