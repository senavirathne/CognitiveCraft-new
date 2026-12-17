package cc.platform;
import java.util.*;
import java.util.function.Consumer;
public final class Scheduler<T> {
    private final Map<UUID,T> active=new LinkedHashMap<>();
    public boolean admit(UUID principal,T run){
        return active.size()<32 && active.putIfAbsent(principal,run)==null;
    }
    public void release(UUID principal,T run){active.remove(principal,run);}
    public T find(UUID principal){return active.get(principal);}
    public void slice(Consumer<T> tick){List.copyOf(active.values()).forEach(tick);}
}
