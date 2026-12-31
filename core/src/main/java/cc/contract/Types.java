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
    public sealed interface Event permits Span, Decision {
        int version();
        String run();
        String trace();
        boolean simulated();
    }
    public record Span(int version,String run,String trace,String span,String parent,Component component,
                       int depth,Binding binding,String choice,long ticks,double millis,String outcome,
                       boolean simulated,boolean previewOnly) implements Event {}
    public record Decision(int version,String run,String trace,String component,String point,
                           List<String> options,String selection,String reason,int ruleVersion,
                           boolean simulated) implements Event {
        public Decision { options=List.copyOf(options); }
    }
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
    // Routing selects the consumer. A purpose selects what that consumer may inspect.
    public sealed interface Purpose permits Action, Enrollment, Naming {}
    public enum Action implements Purpose { REQUEST, CITIZENS, CATALOG, INFERENCE }
    public record Enrollment(UUID villager) implements Purpose {
        public Enrollment { Objects.requireNonNull(villager); }
    }
    public record Naming(UUID villager,String label) implements Purpose {
        public Naming { Objects.requireNonNull(villager); Objects.requireNonNull(label); }
    }
    public record Intent(Form form,String operation,String key,Map<String,String> arguments,
                         boolean simulated,Purpose purpose) implements Value {
        public Intent {
            arguments=Map.copyOf(arguments);
            Objects.requireNonNull(purpose);
            if(purpose!=Action.REQUEST){
                boolean view=purpose==Action.CATALOG || purpose==Action.INFERENCE;
                if(form!=Form.COMMAND || !(view?"catalog":"identity").equals(operation)
                        || !"generic".equals(key) || !arguments.isEmpty())
                    throw new IllegalArgumentException("inconsistent command purpose");
            }
        }
        public Intent(Form form,String operation,String key,Map<String,String> arguments,boolean simulated){
            this(form,operation,key,arguments,simulated,Action.REQUEST);
        }
    }
    public enum Answer { ENROLLED, ENROLLMENT_UNAVAILABLE, CITIZENS, CATALOG, INFERENCE_UNAVAILABLE,
        TASK_DENIED,TASK_INVALID,TASK_ACTOR,TASK_TARGET,TASK_REACH,TASK_SUPPLY,TASK_SPACE,TASK_CARRY,TASK_OBSERVED,
        LOOKUP_UNAVAILABLE,LOOKUP_STALE,LOOKUP_DENIED,LOOKUP_UNSUPPORTED,LOOKUP_BLOCKED,
        LOOKUP_MISSING,LOOKUP_KNOWN,LOOKUP_INCOMPATIBLE,LOOKUP_PLANNING,
        LOOKUP_ACTOR,LOOKUP_TARGET,LOOKUP_REACH,LOOKUP_SUPPLY,LOOKUP_SPACE,LOOKUP_CARRY,
        LOOKUP_QUARANTINED,LOOKUP_INVALID,CELL_TRIAL,CELL_READ,CELL_REFUSED,CELL_NO_MODEL,MOVE_ARRIVED,MOVE_STOPPED,HARVESTED,HARVEST_REFUSED,PICKED_UP,PICKUP_REFUSED,INVENTORY_READ,INVENTORY_REFUSED,DEPOSITED,DEPOSIT_REFUSED }
    public record CommandReply(Answer answer,List<UUID> villagers,int total,Optional<Cells.Result> observation,
                               Optional<cc.execution.inventoryread.Contract.Result> inventory) {
        public CommandReply(Answer answer,List<UUID> villagers,int total,Optional<Cells.Result> observation){
            this(answer,villagers,total,observation,Optional.empty());
        }
        public CommandReply(cc.execution.inventoryread.Contract.Result result){
            this(Answer.INVENTORY_READ,List.of(),0,Optional.empty(),Optional.of(result));
        }
        public CommandReply(Answer answer,List<UUID> villagers,int total){this(answer,villagers,total,Optional.empty());}
        public CommandReply(Cells.Result result){
            this(result.trial()?Answer.CELL_TRIAL:Answer.CELL_READ,List.of(),0,Optional.of(result));
        }
        public CommandReply {
            Objects.requireNonNull(answer);
            if((answer==Answer.CELL_TRIAL || answer==Answer.CELL_READ)!=observation.isPresent() ||
               observation.isPresent() && observation.get().trial()!=(answer==Answer.CELL_TRIAL))
                throw new IllegalArgumentException("observation answer");
            if((answer==Answer.INVENTORY_READ)!=inventory.isPresent())
                throw new IllegalArgumentException("inventory answer");
            villagers=List.copyOf(villagers);
            if(total<0 || villagers.size()!=Math.min(16,total) ||
                    new HashSet<>(villagers).size()!=villagers.size() ||
                    (answer==Answer.ENROLLED ? total!=1 : answer!=Answer.CITIZENS && total!=0))
                throw new IllegalArgumentException("invalid reply");
        }
        public CommandReply(Answer answer){this(answer,List.of(),0);}
    }
    public record Scoped(Intent intent,UUID domain,UUID actor,boolean permitted,long revision,
                         boolean simulated,Optional<CommandReply> reply) implements Value {
        public Scoped(Intent intent,UUID domain,UUID actor,boolean permitted,long revision,boolean simulated){
            this(intent,domain,actor,permitted,revision,simulated,Optional.empty());
        }
    }
    public record Inventory(Scoped scope,boolean complete,String support,List<UUID> pins,
                            boolean compatible,boolean prerequisites,boolean simulated,
                            Optional<CommandReply> reply) implements Value {
        public Inventory { pins=List.copyOf(pins); }
        public Inventory(Scoped scope,boolean complete,String support,List<UUID> pins,
                         boolean compatible,boolean prerequisites,boolean simulated){
            this(scope,complete,support,pins,compatible,prerequisites,simulated,Optional.empty());
        }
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
                         Optional<Terminal> terminal,String message,Optional<CommandReply> reply,
                         Optional<cc.execution.movement.Contract.Report> motion,
                         Optional<cc.execution.harvest.Contract.Report> harvest,
                         Optional<cc.execution.pickup.Contract.Report> pickup,
                         Optional<cc.execution.deposit.Contract.TransferReport> deposit,
                         Optional<DeliveryProgress.Recovered> delivery) {
        public Status(UUID run,UUID trace,Phase phase,List<Stage> stages,long remaining,
                      Optional<Terminal> terminal,String message,Optional<CommandReply> reply,
                      Optional<cc.execution.movement.Contract.Report> motion,
                      Optional<cc.execution.harvest.Contract.Report> harvest,
                      Optional<cc.execution.pickup.Contract.Report> pickup,
                      Optional<cc.execution.deposit.Contract.TransferReport> deposit){
            this(run,trace,phase,stages,remaining,terminal,message,reply,motion,harvest,pickup,deposit,Optional.empty());
        }
        public Status(UUID run,UUID trace,Phase phase,List<Stage> stages,long remaining,
                      Optional<Terminal> terminal,String message,Optional<CommandReply> reply,
                      Optional<cc.execution.movement.Contract.Report> motion,
                      Optional<cc.execution.harvest.Contract.Report> harvest,
                      Optional<cc.execution.pickup.Contract.Report> pickup){
            this(run,trace,phase,stages,remaining,terminal,message,reply,motion,harvest,pickup,Optional.empty());
        }
        public Status(UUID run,UUID trace,Phase phase,List<Stage> stages,long remaining,
                      Optional<Terminal> terminal,String message,Optional<CommandReply> reply,
                      Optional<cc.execution.movement.Contract.Report> motion,
                      Optional<cc.execution.harvest.Contract.Report> harvest){
            this(run,trace,phase,stages,remaining,terminal,message,reply,motion,harvest,Optional.empty());
        }
        public Status(UUID run,UUID trace,Phase phase,List<Stage> stages,long remaining,
                      Optional<Terminal> terminal,String message,Optional<CommandReply> reply,
                      Optional<cc.execution.movement.Contract.Report> motion){
            this(run,trace,phase,stages,remaining,terminal,message,reply,motion,Optional.empty());
        }
        public Status(UUID run,UUID trace,Phase phase,List<Stage> stages,long remaining,
                      Optional<Terminal> terminal,String message,Optional<CommandReply> reply){
            this(run,trace,phase,stages,remaining,terminal,message,reply,Optional.empty());
        }
        public Status {
            if(motion.isPresent() && harvest.isPresent())throw new IllegalArgumentException("mixed intents");
            if(pickup.isPresent() && !harvest.equals(Optional.of(pickup.get().ticket().origin())))
                throw new IllegalArgumentException("unrelated pickup");
            if(deposit.isPresent() && !pickup.equals(Optional.of(deposit.get().ticket().pickup())))
                throw new IllegalArgumentException("unrelated deposit");
            Objects.requireNonNull(harvest);stages=List.copyOf(stages);Objects.requireNonNull(reply);
            Objects.requireNonNull(delivery);
            if(delivery.isPresent()){
                boolean live=delivery.orElseThrow().live().isPresent();
                // A live offer has a bounded clock. The writer compares the exact time to the verified close.
                if(phase!=Phase.CLOSED && phase!=Phase.FENCED || terminal.isEmpty() ||
                    (live?remaining<0 || remaining>400:remaining!=0) || stages.size()!=(live?5:0) || reply.isPresent() ||
                    motion.isPresent() || harvest.isPresent() || pickup.isPresent() || deposit.isPresent())
                    throw new IllegalArgumentException("mixed delivery settlement");
            }
        }
        public Status(UUID run,UUID trace,Phase phase,List<Stage> stages,long remaining,
                      Optional<Terminal> terminal,String message){
            this(run,trace,phase,stages,remaining,terminal,message,Optional.empty());
        }
    }
    public sealed interface Submission permits Accepted,Rejected {}
    public record Accepted(UUID run) implements Submission {}
    public record Rejected(Reason reason) implements Submission {}
    public record Snapshot(Scope scope,long epoch,long generation,long revision,Status status) {}
    public enum WriteState { COMMITTED, CONFLICT, FAILED, UNCERTAIN }
    public record Ack(UUID run, Scope scope, long epoch, long generation, long revision,
                      long expectedRevision, long sequence, WriteState state) {
        public Ack { Objects.requireNonNull(state); }
        public Ack(UUID run, Scope scope, long epoch, long generation, long revision, boolean committed) {
            this(run, scope, epoch, generation, revision, revision - 1, revision,
                 committed ? WriteState.COMMITTED : WriteState.CONFLICT);
        }
        public boolean committed() { return state == WriteState.COMMITTED; }
    }
    public enum ReadState { FOUND, MISSING, CORRUPT, UNSUPPORTED_VERSION, CONFLICT, UNAVAILABLE }
    public record ReadResult(List<Snapshot> rows, long cursor, Optional<Reason> failure,
                             long revision, ReadState state) {
        public ReadResult {
            rows = List.copyOf(rows);
            Objects.requireNonNull(failure);
            Objects.requireNonNull(state);
        }
        public ReadResult(List<Snapshot> rows, long cursor, Optional<Reason> failure) {
            this(rows, cursor, failure, 0, failure.isPresent() ? ReadState.UNAVAILABLE
                : rows.isEmpty() && cursor < 0 ? ReadState.MISSING : ReadState.FOUND);
        }
    }
}
