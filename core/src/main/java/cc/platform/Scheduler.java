package cc.platform;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Predicate;
public final class Scheduler<T> {
    private final Map<UUID,T> active=new LinkedHashMap<>();
    public int size(){return active.size();}
    public int count(Predicate<T> selected){
        int count=0;
        for(T run:active.values())if(selected.test(run))count++;
        return count;
    }
    public boolean admit(UUID principal,T run){
        return active.size()<32 && active.putIfAbsent(principal,run)==null;
    }
    public void release(UUID principal,T run){active.remove(principal,run);}
    public T find(UUID principal){return active.get(principal);}
    public void slice(Consumer<T> tick){List.copyOf(active.values()).forEach(tick);}
}
