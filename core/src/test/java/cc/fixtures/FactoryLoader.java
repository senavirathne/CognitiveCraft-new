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
        return bind(h,mode,ticks,disk,null);
    }
    public static App open(ControlledHost h,Mode mode,int ticks,Telemetry telemetry){
        return bind(h,mode,ticks,h,Objects.requireNonNull(telemetry));
    }
    private static App bind(ControlledHost h,Mode mode,int ticks,Storage disk,Telemetry telemetry){
        try{
            Class<?> factory=type();
            App app=telemetry==null
                ? (App)factory.getMethod("bind",UUID.class,Host.class,Mode.class,int.class,Player.class,Storage.class)
                    .invoke(null,h.world,Host.DRIVER,mode,ticks,h,disk)
                : (App)factory.getMethod("bind",UUID.class,Host.class,Mode.class,int.class,Player.class,Storage.class,Telemetry.class)
                    .invoke(null,h.world,Host.DRIVER,mode,ticks,h,disk,telemetry);
            for(int i=0;i<10 && !app.ready();i++)app.tick();
            app.connect(h.a);app.connect(h.b);
            return app;
        }catch(java.lang.reflect.InvocationTargetException e){
            if(e.getCause() instanceof RuntimeException cause)throw cause;
            throw new AssertionError(e.getCause());
        }catch(ReflectiveOperationException e){throw new AssertionError("missing factory",e);}
    }
    public static App driver(ControlledHost h, FullFakes f) throws Exception {
        var method=type().getMethod("bindDriver",UUID.class,Mode.class,int.class,Player.class,Storage.class,Map.class);
        var app=(App)method.invoke(null,h.world,Mode.SIMULATION,1,h,h,f.ports());
        for(int n=0;n<10&&!app.ready();n++)app.tick();
        if(!app.ready())throw new AssertionError("driver recovery");
        app.connect(h.a);app.connect(h.b);
        return app;
    }
    public static Envelope cmd(String s){return new Envelope(Form.COMMAND,s);}
    public static UUID submit(App app,PrincipalSource p,String text){
        var future=app.submit(p,cmd(text)).toCompletableFuture();
        for(int i=0;i<3&&!future.isDone();i++)app.tick();
        if(!future.isDone())throw new AssertionError("submission stalled");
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
