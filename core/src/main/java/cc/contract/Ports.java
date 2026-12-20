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
    public interface World {
        Optional<UUID> read(Query query);
        Step<UUID> apply(Permit permit, UUID intent);
    }
    public interface Models { Step<UUID> propose(Context context,String role,UUID snapshot); }
}
