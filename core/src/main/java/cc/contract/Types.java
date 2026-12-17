package cc.contract;

import java.util.*;
import cc.contract.Outcomes.*;

public final class Types {
    private Types() {}
    public enum Binding { REAL, SIMULATED, UNAVAILABLE }
    public enum Mode { SIMULATION, PRODUCTION }
    public enum Host { DRIVER, SERVER }
    public enum Component { Domain, Understanding, Knowledge, Resolver, Research, Coordination, Execution }
    public enum Phase { PENDING, ACTIVE, CLEANUP, CLOSING, RECONCILING, CLOSED, FENCED }
    public enum Form { COMMAND, CHAT }
    public record PrincipalSource(UUID world, UUID principal, long epoch, Host host) {}
    public record Scope(UUID world, UUID principal, UUID domain, Mode mode) {}
    public record Envelope(Form form, String payload) {}
    public record Budget(long start, long deadline, int reserve) {}
    public record Context(Scope scope, long epoch, UUID run, long generation, long deadline,
                          Budget budget, long sequence, UUID predecessor, long tick, boolean preview) {}
    public record Handle<T>(Component owner, long sequence, long generation) {}
    public record CleanupToken(UUID run, long generation, long deadline) {}
    public record Stage(Component owner, Binding binding, long sequence, String code,
                        UUID evidence, UUID predecessor, UUID output, int version, long ticks,
                        boolean previewOnly) {}
    public sealed interface Step<T> permits Ready, Waiting, Halt { Stage stage(); }
    public record Ready<T>(T value, Stage stage) implements Step<T> {}
    public record Waiting<T>(Handle<T> handle, long nextTick, Stage stage) implements Step<T> {}
    public record Halt<T>(Failure failure, Stage stage) implements Step<T> {}
    public sealed interface Value permits Intent, Scoped, Inventory, Resolution, Assessment, Publication,
                                          Assignment, Progress { boolean simulated(); }
    public record Intent(Form form,String operation,String key,Map<String,String> arguments,
                         boolean simulated) implements Value {
        public Intent { arguments=Map.copyOf(arguments); }
    }
    public record Scoped(Intent intent,UUID domain,UUID actor,boolean permitted,long revision,
                         boolean simulated) implements Value {}
    public record Inventory(Scoped scope,boolean complete,String support,List<UUID> pins,
                            boolean compatible,boolean prerequisites,boolean simulated) implements Value {
        public Inventory { pins=List.copyOf(pins); }
    }
    public record Resolution(Inventory inventory,Route route,List<Reason> reasons,Optional<UUID> pin,
                             long revision,boolean simulated) implements Value {
        public Resolution { reasons=List.copyOf(reasons); }
    }
    public record Assessment(UUID evidence,UUID candidate,long allowance,boolean recommend,
                             boolean simulated) implements Value {}
    public record Publication(UUID evidence,long revision,boolean simulated) implements Value {}
    public record Assignment(UUID job,UUID actor,List<UUID> closure,long allowance,long generation,
                             int remaining,boolean requiresCheck,boolean simulated) implements Value {
        public Assignment { closure=List.copyOf(closure); }
    }
    public record Progress(int requested,int confirmed,Phase phase,Effects effects,int remaining,
                           Reason reason,boolean simulated) implements Value {}
    public record Status(UUID run,UUID trace,Phase phase,List<Stage> stages,long remaining,
                         Optional<Terminal> terminal,String message) {
        public Status { stages=List.copyOf(stages); }
    }
    public sealed interface Submission permits Accepted,Rejected {}
    public record Accepted(UUID run) implements Submission {}
    public record Rejected(Reason reason) implements Submission {}
    public record Snapshot(Scope scope,long epoch,long generation,long revision,Status status) {}
    public record Ack(UUID run,Scope scope,long epoch,long generation,long revision,boolean committed) {}
    public record ReadResult(List<Snapshot> rows,long cursor,Optional<Reason> failure) {
        public ReadResult { rows=List.copyOf(rows); }
    }
}
