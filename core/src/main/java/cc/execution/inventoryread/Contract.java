package cc.execution.inventoryread;

import cc.contract.Cells;
import cc.contract.Lookup;
import cc.contract.Ports.World;
import cc.contract.Tasks;
import cc.contract.Types.Mode;
import cc.contract.Types.Scope;
import java.util.*;
import java.util.function.BooleanSupplier;

/** Ordered native inventory facts and the existing pickup gain comparison. */
public interface Contract {
    int ACTOR_SLOTS = 8;
    int DESTINATION_SLOTS = 27;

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
    record SlotInfo(Slot stack, boolean acceptsItem, int stackLimit) {
        public SlotInfo {
            Objects.requireNonNull(stack);
            if (stackLimit < 0 || stackLimit > 99) throw new IllegalArgumentException("stack limit");
        }

        int room(String item) {
            if (!acceptsItem || stack.count() > 0 && !stack.item().equals(item)) return 0;
            return Math.max(0, stackLimit - stack.count());
        }
    }

    record Slots(List<SlotInfo> ordered) {
        public Slots {
            ordered = List.copyOf(ordered);
            if (ordered.isEmpty() || ordered.size() > DESTINATION_SLOTS)
                throw new IllegalArgumentException("inventory size");
        }

        public int stock(String item) {
            return ordered.stream().map(SlotInfo::stack).filter(slot -> item.equals(slot.item()))
                .mapToInt(Slot::count).sum();
        }

        public int room(String item) {
            return ordered.stream().mapToInt(slot -> slot.room(item)).sum();
        }
    }

    record Ticket(Cells.Claim claim, Tasks.Read read) {
        public Ticket {
            var plan = claim.plan();
            var first = plan.request().authorized();
            if (!plan.trial() || !plan.program().readsInventory() ||
                !Lookup.sameRun(read.context(), first.context(), 1, first.context().predecessor()) ||
                !read.subject().equals(first.subject()) || !read.grant().equals(first.grant()) ||
                !read.intent().equals(first.intent()) || read.quantity() != 1)
                throw new IllegalArgumentException("inventory claim");
        }
    }

    /** The implementation owns native references. It may confirm a reading in its original turn only. */
    interface Reference {
        Optional<View> recheck();
    }

    record View(Ticket ticket, long revision, Slots actorInventory, Slots destinationInventory) {
        public View {
            Objects.requireNonNull(ticket);
            requireInventories(revision, actorInventory, destinationInventory);
        }

        public Result result() {
            var context = ticket.read().context();
            var grant = ticket.read().grant();
            return new Result(context.scope(), context.run(), context.epoch(), context.generation(),
                context.tick(), context.deadline(), grant.actor(), grant.dimension(), grant.target(),
                grant.item(), ticket.claim().plan().program().pin(), revision, actorInventory, destinationInventory);
        }
    }

    /** Durable observation values. The result confers no authority to use either inventory. */
    record Result(Scope scope, UUID run, long epoch, long generation, long tick, long deadline,
                  UUID actor, String dimension, Tasks.Point destination, String item, String pin,
                  long revision, Slots actorInventory, Slots destinationInventory) {
        public Result {
            Objects.requireNonNull(run);
            Objects.requireNonNull(actor);
            Objects.requireNonNull(destination);
            requireInventories(revision, actorInventory, destinationInventory);
            if (scope.mode() != Mode.PRODUCTION || epoch < 0 || generation < 1 || tick < 0 ||
                deadline <= tick || deadline - tick <= 120 || deadline - tick > 400 ||
                !dimension.matches("[a-z0-9_.:/-]{1,96}") ||
                !item.matches("[a-z0-9_.-]{1,96}:[a-z0-9_./-]{1,96}") ||
                !pin.matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("inventory result");
        }
    }

    private static void requireInventories(long revision, Slots actor, Slots destination) {
        if (revision < 0 || actor.ordered().size() != ACTOR_SLOTS ||
            destination.ordered().size() != DESTINATION_SLOTS)
            throw new IllegalArgumentException("inventory observation");
    }

    default Optional<View> read(Ticket ticket, World world, BooleanSupplier authorized) {
        return Optional.empty();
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
