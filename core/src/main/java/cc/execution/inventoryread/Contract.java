package cc.execution.inventoryread;

import java.util.*;

/** Complete ordered actor slots. Accept only native stacks identical to the default components. */
public interface Contract {
    record Slot(String item,int count){
        public Slot {
            if(count<0 || count>99 || (count==0 ? !item.isEmpty() :
                !item.matches("[a-z0-9_.-]{1,96}:[a-z0-9_./-]{1,96}")))
                throw new IllegalArgumentException("slot");
        }
    }
    record Stock(UUID actor,List<Slot> slots){
        public Stock {
            Objects.requireNonNull(actor);
            slots=List.copyOf(slots);
            if(slots.isEmpty() || slots.size()>64)throw new IllegalArgumentException("inventory bounds");
        }
    }
    static int gain(Stock before,Stock after,String item){
        if(!before.actor().equals(after.actor()) || before.slots().size()!=after.slots().size())return -1;
        int gain=0;
        for(int i=0;i<before.slots().size();i++){
            var a=before.slots().get(i);var b=after.slots().get(i);
            if(a.equals(b))continue;
            if(!item.equals(b.item()) || a.count()!=0 && !item.equals(a.item()) || b.count()<=a.count())return -1;
            gain+=b.count()-a.count();
        }
        return gain;
    }
    int gained(Stock before,Stock after,String item);
}
