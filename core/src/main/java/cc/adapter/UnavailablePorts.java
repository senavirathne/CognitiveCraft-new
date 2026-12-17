package cc.adapter;
import cc.contract.Ports.*;
import cc.contract.Types.*;
import java.util.*;
public final class UnavailablePorts implements World,Models,Player {
    public Optional<UUID> read(Query query){return Optional.empty();}
    public Step<UUID> apply(Permit permit,UUID intent){throw new UnsupportedOperationException();}
    public Step<UUID> propose(Context context,String role,UUID snapshot){throw new UnsupportedOperationException();}
    public boolean receive(PrincipalSource who,Envelope input){return false;}
    public List<UUID> suggest(PrincipalSource who,boolean only){return List.of();}
    public void reply(PrincipalSource who,String text){throw new UnsupportedOperationException();}
}
