package cc.platform;
import java.util.UUID;
import java.nio.charset.StandardCharsets;
import cc.contract.Types.*;

public final class Context {
    private Context(){}
    public static Scope scope(PrincipalSource who, Mode mode){
        String key=who.world()+"/"+who.principal()+"/"+mode;
        return new Scope(who.world(),who.principal(),UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)),mode);
    }
    public static boolean match(Snapshot s,Ack ack){
        return ack!=null && s.status().run().equals(ack.run()) && s.scope().equals(ack.scope())
            && s.epoch()==ack.epoch() && s.generation()==ack.generation() && s.revision()==ack.revision()
            && ack.expectedRevision()==s.revision()-1 && ack.sequence()==s.revision() && ack.state()!=null;
    }
}
