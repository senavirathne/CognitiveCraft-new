package cc.fixtures;

import java.nio.file.Path;
import java.util.*;
import cc.App;
import cc.contract.Ports.*;
import cc.contract.Types.*;

public final class FactoryLoader {
    public static Class<?> type(){
        try {return Class.forName("cc.Composition");}
        catch(ClassNotFoundException e){throw new AssertionError("missing production composition");}
    }
    public static Storage files(Path path) throws Exception {
        return (Storage)type().getMethod("files",Path.class).invoke(null,path);
    }
    public static App open(ControlledHost h,Mode mode,int ticks){return open(h,mode,ticks,h);}
    public static App open(ControlledHost h,Mode mode,int ticks,Storage disk){
        try{
            App app=(App)type().getMethod("bind",UUID.class,Host.class,Mode.class,int.class,Player.class,Storage.class)
                .invoke(null,h.world,Host.DRIVER,mode,ticks,h,disk);
            for(int i=0;i<10 && !app.ready();i++)app.tick();
            app.connect(h.a);app.connect(h.b);
            return app;
        }catch(ReflectiveOperationException e){throw new IllegalArgumentException(e);}
    }
    public static Envelope cmd(String s){return new Envelope(Form.COMMAND,s);}
    public static UUID submit(App app,PrincipalSource p,String text){
        var future=app.submit(p,cmd(text)).toCompletableFuture();
        for(int i=0;i<3&&!future.isDone();i++)app.tick();
        return ((Accepted)future.join()).run();
    }
    public static Status finish(App app,PrincipalSource p,UUID id){
        for(int i=0;i<402;i++){
            var status=app.status(p,id);
            if(status.terminal().isPresent())return status;
            app.tick();
        }
        throw new AssertionError("deadline exceeded");
    }
}
