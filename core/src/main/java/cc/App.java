package cc;
import cc.contract.Types.*;
import java.util.*;
import java.util.concurrent.CompletionStage;

public interface App extends AutoCloseable {
    CompletionStage<Submission> submit(PrincipalSource source, Envelope input);
    Status status(PrincipalSource source, UUID run);
    Status cancel(PrincipalSource source, UUID run);
    boolean receive(PrincipalSource source, Envelope input);
    List<UUID> suggest(PrincipalSource source, boolean cancellable);
    void connect(PrincipalSource source);
    void disconnect(PrincipalSource source);
    boolean ready();
    void tick();
    void close();
}
