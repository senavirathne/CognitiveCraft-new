package cc.adapter;
import java.util.*;
import java.util.function.BiConsumer;
import cc.App;
import cc.contract.Types.*;
import cc.contract.Ports.Player;
public final class Driver implements Player {
    private final BiConsumer<PrincipalSource,String> sink;
    private App app;
    public Driver(BiConsumer<PrincipalSource,String> sink){this.sink=sink;}
    public void attach(App service){if(app!=null)throw new IllegalStateException();app=service;}
    public boolean receive(PrincipalSource who,Envelope input){return app.receive(who,input);}
    public List<UUID> suggest(PrincipalSource who,boolean cancellable){return app.suggest(who,cancellable);}
    public void reply(PrincipalSource who,String message){sink.accept(who,message);}
}
