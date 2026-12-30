package cc.execution.harvest;

import cc.contract.Cells;
import cc.contract.Lookup;
import cc.contract.Tasks;
import cc.contract.Types.*;
import java.util.*;

/** One execution attempt for one explicitly bound source cell. Values alone never grant dispatch. */
public interface Contract {
    record Ticket(Scope scope,UUID run,UUID trace,long epoch,long generation,long deadline,
                  Tasks.Grant grant,String pin) {
        public Ticket {
            Objects.requireNonNull(run);Objects.requireNonNull(trace);
            if(scope.mode()!=Mode.PRODUCTION || !scope.world().equals(grant.world()) ||
                !scope.principal().equals(grant.principal()) || epoch<0 || generation<1 || deadline<400 ||
                grant.width()!=1 || grant.depth()!=1 || grant.first().equals(grant.target()) ||
                !Cells.digest(new Lookup.Body(grant.key(),1,1,"HARVEST source",List.of())).equals(pin) &&
                !Cells.Program.collectionPin(grant.key()).equals(pin) &&
                !Cells.Program.depositPin(grant.key()).equals(pin))
                throw new IllegalArgumentException("harvest binding");
        }
        public boolean collecting(){
            return Cells.Program.collectionPin(grant.key()).equals(pin) ||
                Cells.Program.depositPin(grant.key()).equals(pin);
        }
        public boolean matches(Context now){
            return !now.preview() && scope.equals(now.scope()) && run.equals(now.run()) && now.epoch()==epoch
                && now.generation()==generation && now.deadline()==deadline && now.tick()>=deadline-400
                && now.tick()<deadline-120 && now.budget().equals(new Budget(deadline-400,deadline,120));
        }
    }
    record Drop(UUID entity,String item,int count){
        public Drop {
            Objects.requireNonNull(entity);
            if(!item.matches("[a-z0-9_.-]{1,96}:[a-z0-9_./-]{1,96}") || count<1 || count>99)
                throw new IllegalArgumentException("invalid drop");
        }
    }
    /** Include all observed byproducts. Never infer collection or delivery. */
    record Change(Ticket ticket,long tick,long revision,Cells.State before,Cells.State after,List<Drop> drops){
        public Change {
            Objects.requireNonNull(after);
            drops=List.copyOf(drops);
            if(tick<ticket.deadline()-400 || tick>=ticket.deadline()-120 || revision<0 ||
                !before.block().equals(ticket.grant().crop()) || drops.size()>64 ||
                drops.stream().map(Drop::entity).distinct().count()!=drops.size())
                throw new IllegalArgumentException("invalid harvest observations");
        }
        public int units(){
            return drops.stream().filter(d->d.item().equals(ticket.grant().item())).mapToInt(Drop::count).sum();
        }
    }
    enum Outcome { ARMED, DENIED, HARVESTED, UNCERTAIN }
    record Report(Ticket ticket,Outcome outcome,Optional<Change> change){
        public Report {
            Objects.requireNonNull(ticket);Objects.requireNonNull(outcome);
            if(change.isPresent() && (!ticket.equals(change.get().ticket()) ||
                    outcome==Outcome.ARMED || outcome==Outcome.DENIED) ||
                outcome==Outcome.HARVESTED && (change.isEmpty() || change.get().units()<1 ||
                    change.get().before().block().equals(change.get().after().block())))
                throw new IllegalArgumentException("unproven harvest");
        }
        public Report(Ticket ticket,Outcome outcome){this(ticket,outcome,Optional.empty());}
    }
    /** Bound by the live World port. The host must recheck permissions and the observed source. */
    @FunctionalInterface interface Action { Report perform(); }
    Report execute();
}
