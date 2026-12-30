package cc.contract;
import java.util.*;
import java.util.concurrent.CompletionStage;
import cc.contract.Types.*;

public final class Ports {
    private Ports() {}
    public interface Player {
        boolean receive(PrincipalSource source, Envelope input);
        List<UUID> suggest(PrincipalSource source, boolean cancellable);
        void reply(PrincipalSource recipient,String message);
    }
    /** Only a registered server adapter can observe native interaction rights. */
    public interface EntityAccess {
        boolean canEnroll(PrincipalSource player, UUID villager);
    }
    public interface Membership {
        CommandReply citizens(Scope scope);
        boolean eligible(Scope scope, UUID villager);
    }
    public interface Storage extends AutoCloseable {
        CompletionStage<ReadResult> read(Optional<Scope> scope,long cursor,int limit);
        CompletionStage<Ack> compareAndSet(Scope scope,Snapshot snapshot,long expected);
        void close();
    }
    /** Offers never wait. A rejected or failed offer counts as one drop. */
    public interface Telemetry {
        byte[] key();
        boolean offer(Event event);
        void dropped();
    }
    public interface Clock { long tick(); }
    public record Query(UUID actor,long revision) {}
    public record Permit(UUID actor,UUID intent) {}
    /** Each physical method needs its own grant. A previous host cannot opt in implicitly. */
    public interface World {
        default Optional<cc.execution.harvest.Contract.Action> collectingHarvest(
                cc.execution.harvest.Contract.Ticket ticket,Cells.Sample source,
                java.util.function.Consumer<cc.execution.pickup.Contract.Carrier> capture){
            return Optional.empty();
        }
        default Optional<cc.execution.harvest.Contract.Action> harvest(
                cc.execution.harvest.Contract.Ticket ticket,Cells.Sample source){
            return Optional.empty();
        }
        default Optional<cc.execution.movement.Contract.Navigator> navigation(
                cc.execution.movement.Contract.Ticket intent,Cells.Sample source){
            return Optional.empty();
        }
        default Optional<cc.execution.targetlookup.Contract.Scan> sources(Tasks.Read request,boolean witness){
            return Optional.empty();
        }
        default Optional<Cells.Sample> cell(Tasks.Read request){return Optional.empty();}
        default Optional<Cells.Sample> witness(Tasks.Read request){return Optional.empty();}
        default Optional<cc.execution.inventoryread.Contract.Reference> inventory(
                cc.execution.inventoryread.Contract.Ticket ticket) {
            return Optional.empty();
        }
        /** Observes and retains a live destination without mutating it. */
        default Optional<cc.execution.deposit.Contract.Destination> bindDeposit(
                cc.execution.deposit.Contract.TransferTicket ticket,PrincipalSource subject){
            return Optional.empty();
        }
        default Tasks.Observation observe(Tasks.Read request){
            return new Tasks.Blocked(request,Tasks.Blocker.TARGET);
        }
        Optional<UUID> read(Query query);
        Step<UUID> apply(Permit permit, UUID intent);
    }
    public interface Models { Step<UUID> propose(Context context,String role,UUID snapshot); }
}
