package cc.platform;
import cc.contract.Types.*;
import java.util.concurrent.ArrayBlockingQueue;
public final class Recorder {
    public record Entry(Component owner,Binding binding,long tick,boolean preview){}
    private final ArrayBlockingQueue<Entry> entries;
    private long drops;
    public Recorder(boolean enabled){entries=enabled?new ArrayBlockingQueue<>(64):null;}
    public void record(Stage stage,long tick){
        if(entries!=null && !entries.offer(new Entry(stage.owner(),stage.binding(),tick,stage.previewOnly()))) drops++;
    }
    public Entry poll(){return entries==null?null:entries.poll();}
    public long drops(){return drops;}
}
