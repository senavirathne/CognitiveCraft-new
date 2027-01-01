package cc.adapter;

import cc.research.generationrequest.Contract.Format;
import cc.research.generationrequest.Contract.Operation;

import cc.platform.Lifecycle.AdmissionStore;
import cc.platform.Recorder;
import cc.contract.Types.*;
import cc.contract.Cells;
import cc.contract.LearnedArtifact;
import cc.contract.LearnedArtifact.Defect;
import cc.knowledge.artifactstore.LearnedCatalog.State;
import cc.contract.LearnedExecution;
import cc.contract.LearnedWork;
import cc.contract.LearnedTrial;
import cc.contract.Learning;
import cc.contract.DeliveryProgress;
import cc.contract.DeliveryProgress.Continuation;
import cc.contract.DeliveryProgress.Demand;
import cc.execution.deposit.Contract.TransferChange;
import cc.execution.deposit.Contract.TransferReport;
import cc.execution.deposit.Contract.TransferTicket;
import cc.execution.movement.BatchRoute;
import cc.contract.Tasks;
import cc.contract.Outcomes.*;
import cc.platform.Lifecycle;
import cc.platform.StorageWorker;
import java.io.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import static java.nio.file.StandardOpenOption.*;

public final class FileStore implements AdmissionStore,cc.contract.Ports.Membership,cc.contract.Tasks.Directory {
    private volatile cc.knowledge.artifactstore.LearnedCatalog catalog;
    public cc.knowledge.artifactstore.Contract catalog(){return learnedCatalog();}
    public cc.knowledge.artifactstore.LearnedCatalog learnedCatalog(){return Objects.requireNonNull(catalog);}
    private volatile TaskDirectory tasks=TaskDirectory.EMPTY;
    private volatile String operatorRepair = "";

    // This optional, single-purpose file never grants enrollment, teaching or ordinary work.
    // Read on the storage or provider worker. The host only uses the published snapshot.
    private String readRepairPermission() {
        Path path = root.resolve("repair.v1");
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return "";
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] data = input.readNBytes(2049);
            if (data.length > 2048) return "";
            var value = new String(data, java.nio.charset.StandardCharsets.US_ASCII);
            return value.endsWith("\n") ? value.substring(0, value.length() - 1) : value;
        } catch (IOException | SecurityException denied) { return ""; }
    }

    public Optional<Learning.Repair> repairFor(cc.contract.Lookup.Request query, UUID run, Intent repair) {
        var request = query.authorized();
        var grant = request.grant();
        if (!request.context().run().equals(run) || !"work".equals(request.intent().operation())
            || !new Intent(Form.COMMAND, "repair", request.intent().key(), request.intent().arguments(), false).equals(repair)
            || !learnedCatalog().authorized(query)
            || !tasks.permitsLearningTrial(grant, request.quantity())
            || tasks.learningFormat(grant).orElse(null) != Format.SEQUENTIAL) return Optional.empty();
        var state = learnedState(query.key());
        if (state == null || !state.quarantined() || state.consumed().filter(id -> !id.equals(run)).isPresent())
            return Optional.empty();
        var failure = state.defect().orElseThrow().work().request();
        if (!failure.grant().equals(grant) || failure.quantity() != request.quantity()) return Optional.empty();
        return state.origin().filter(link -> link.permission(grant, request.quantity()).equals(operatorRepair));
    }

    /** The model worker repeats the operator check after model discovery, before sending a prompt. */
    public boolean currentRepairPermission(Learning.Attempt attempt) {
        if (attempt.repair().isEmpty()) return false;
        String expected = attempt.repair().get().permission(attempt.grant(), attempt.quantity());
        if (!expected.equals(operatorRepair) || !expected.equals(readRepairPermission())) return false;
        var current = TaskDirectory.load(root.resolve("tasks.v1"), attempt.scope().world());
        return current.permitsLearningTrial(attempt.grant(), attempt.quantity())
            && current.learningFormat(attempt.grant()).orElse(null) == Format.SEQUENTIAL;
    }
    public Optional<Cells.Policy> policy(Tasks.Grant grant){return tasks.policy(grant);}
    public boolean supportsTwoCellDelivery(Tasks.Grant grant){return tasks.supportsTwoCellDelivery(grant);}
    public boolean permitsLearning(Tasks.Grant grant) {
        return tasks.permitsLearning(grant);
    }

    public Optional<Format> learningFormat(Tasks.Grant grant) {
        return tasks.learningFormat(grant);
    }

    public boolean permitsLearningTrial(LearnedExecution.Request request) {
        return tasks.permitsLearningTrial(request.grant(), request.quantity());
    }

    public boolean permitsLearningTrial(LearnedExecution.Request request, Format format) {
        var current = tasks;
        return current.learningFormat(request.grant()).filter(format::equals).isPresent()
            && current.permitsLearningTrial(request.grant(), request.quantity());
    }
    private Cells.Index methods(){
        var view=published;
        return view==null?new Cells.Index(0,Map.of()):view.methods();
    }
    public boolean registered(String key){return tasks.registered(key);}
    public Optional<cc.contract.Tasks.Grant> lookup(Scope scope,Intent intent){return tasks.lookup(scope,intent);}
    // Closing any descriptor for a POSIX lock file can drop this process's
    // lock, even after a failed overlapping lock attempt. Claim the real
    // directory before opening the channel and release it after close.
    private static final int DRAIN_SECONDS=5;
    private record LocalOwner(Path directory,FileStore store) implements AutoCloseable {
        private static final ConcurrentMap<Path,LocalOwner> active=new ConcurrentHashMap<>();
        public void close(){
            synchronized(store){
                if(!store.closing)active.remove(directory,this);
            }
        }
    }
    private final CountDownLatch released=new CountDownLatch(1);
    private LocalOwner lastClaim;
    private LocalOwner claimDirectory()throws IOException{
        var path=root.toRealPath();
        var owner=new LocalOwner(path,this);
        LocalOwner previous;
        synchronized(this){
            if(closing && lastClaim!=null && !lastClaim.directory.equals(path))
                throw new IOException("store moved during shutdown");
            previous=LocalOwner.active.putIfAbsent(path,owner);
            if(previous==null || previous.store==this)return lastClaim=owner;
        }
        // A closing worker retains its claim through every accepted operation.
        // Only the new worker waits. A live or intervening owner still conflicts.
        try{
            if(previous.store.closing && previous.store.released.await(DRAIN_SECONDS,TimeUnit.SECONDS)){
                synchronized(this){
                    if(LocalOwner.active.putIfAbsent(path,owner)==null)return lastClaim=owner;
                }
            }
        }catch(InterruptedException interrupted){
            Thread.currentThread().interrupt();
        }
        throw new java.nio.channels.OverlappingFileLockException();
    }
    private final Path root;
    private final StorageWorker worker=new StorageWorker();
    private record Cursor(Optional<Scope> scope,int offset,List<Path> paths,long view) {}
    private final Map<Long,Cursor> cursors=new LinkedHashMap<>();
    private long generation=-1;
    private long nextCursor;
    // Sample on the serialized worker only. An unchanged permission check never
    // proves a write landed or renews a failed publication.
    private boolean denied;
    private volatile long accessRestorations;
    public long accessRestorations(){return accessRestorations;}
    private boolean publicationAccess(){
        if(!Files.isWritable(root) || !Files.isWritable(root.resolve(".lock")))return false;
        if(book==null)return true;
        var log=events(book.slot);
        return Files.notExists(log,LinkOption.NOFOLLOW_LINKS)
            || Files.isRegularFile(log,LinkOption.NOFOLLOW_LINKS) && Files.isWritable(log);
    }
    private static final int MAX_BYTES=65536;
    private static final int INVENTORY_RESULT_VERSION=12,DEPOSIT_VERSION=13;
    private static final int MAX_RUNS=8192,EXPIRY=MAX_RUNS/8;
    private static boolean runFile(Path path){return path.getFileName().toString().endsWith(".run");}
    private final Path telemetryDirectory;
    private volatile Export export;
    private CompletableFuture<Void> flushing,drain;
    private volatile boolean closing;
    public FileStore(Path root){this(root,null);}
    private FileStore(Path root,Path telemetryDirectory){
        this.root=root.toAbsolutePath().normalize();
        this.telemetryDirectory=telemetryDirectory;
    }
    public static FileStore server(Path world,Mode mode,String directory){
        Path root=world.resolve("cognitivecraft").resolve(mode.name().toLowerCase(Locale.ROOT));
        return new FileStore(root,directory==null?null:Path.of(directory));
    }
    static void uuid(DataOutputStream out,UUID id)throws IOException{
        out.writeLong(id.getMostSignificantBits());out.writeLong(id.getLeastSignificantBits());
    }
    static UUID uuid(DataInputStream in)throws IOException{return new UUID(in.readLong(),in.readLong());}
    private static boolean commandResult(Status status){
        return status.reply().isPresent() || !status.stages().isEmpty() && status.stages().getFirst().binding()==Binding.REAL;
    }
    private static boolean learnedRecovery(Status status) {
        return status.delivery().filter(DeliveryProgress.Recovered::learnedRecovery).isPresent();
    }

    private static boolean nativeLearningResult(Status status) {
        return status.delivery().flatMap(DeliveryProgress.Recovered::live).isPresent()
            && status.stages().size() == 5 && "LEARNED_TRIAL".equals(status.stages().getLast().code());
    }

    private static boolean nativeWorkResult(Status status) {
        return status.delivery().flatMap(DeliveryProgress.Recovered::live).isPresent()
            && status.stages().size() == 5 && "LEARNED_WORK".equals(status.stages().getLast().code());
    }

    private static boolean learningResult(Status status) {
        return commandResult(status) && status.terminal().flatMap(Terminal::last)
            .filter(ResearchEnd.NOT_ADMITTED::equals).isPresent();
    }

    private static byte[] encode(Snapshot s)throws IOException{
        var buf=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(buf)){
            var scope=s.scope();var status=s.status();
            var terminal=status.terminal();
            boolean extended=terminal.isPresent() && (!terminal.get().effects().equals(Lifecycle.NONE)
                || terminal.get().last().isPresent());
            // v3 distinguishes an armed start or its unresolved, zero-stage interruption.
            boolean intent=status.phase()==Phase.PENDING || extended && status.stages().isEmpty();
            // v4 records refusal independently of interruption before the first step.
            // v5 is private from its first byte. Only a separate decision opens the run.
            boolean observation=status.reply().flatMap(CommandReply::observation).isPresent();
            boolean inventory=status.reply().flatMap(CommandReply::inventory).isPresent();
            boolean collection=status.harvest().map(h->h.ticket().collecting()).orElse(false);
            boolean deposit=status.deposit().isPresent();
            boolean delivery=status.delivery().isPresent();
            boolean learned = learningResult(status);
            boolean live=status.delivery().filter(result->result.live().isPresent()).isPresent();
            if(status.harvest().isPresent())out.writeInt(deposit?DEPOSIT_VERSION:collection?11:10);
            if(status.motion().isPresent())out.writeInt(status.motion().get().workSamples()<0?8:9);
            out.writeInt(nativeWorkResult(status)?LEARNED_WORK_VERSION:
                nativeLearningResult(status)?LEARNED_DELIVERY_VERSION:learned?LEARNING_SETTLEMENT_VERSION:
                learnedRecovery(status)?LEARNED_RECOVERY_VERSION:
                live?DELIVERY_LIVE_VERSION:delivery?DELIVERY_RECOVERY_VERSION:
                inventory?INVENTORY_RESULT_VERSION:observation?7:commandResult(status)?6:
                Lifecycle.refused(status)?(s.revision()<=1?5:4):intent?3:extended?2:1);
            uuid(out,scope.world());uuid(out,scope.principal());uuid(out,scope.domain());out.writeUTF(scope.mode().name());
            out.writeLong(s.epoch());out.writeLong(s.generation());out.writeLong(s.revision());
            uuid(out,status.run());uuid(out,status.trace());out.writeLong(status.remaining());
            if(status.harvest().isPresent())HarvestCodec.write(out,status.harvest().get());
            if(collection)PickupCodec.write(out,status);
            if(deposit)DepositCodec.write(out,status.deposit().orElseThrow());
            if(status.motion().isPresent())MotionCodec.write(out,status.motion().get());
            writeStages(out,status.stages());
            out.writeBoolean(status.terminal().isPresent());
            if(status.terminal().isPresent()){
                var end=status.terminal().get();
                out.writeUTF(end.shell().name());out.writeUTF(end.reason().name());
                if(delivery)DeliveryJournal.writeRecovered(out,status.delivery().orElseThrow());
                else if(learned)out.writeBoolean(false);
                else if(commandResult(status)){
                    out.writeBoolean(status.reply().isPresent());
                    if(status.reply().isPresent()){
                        var reply=status.reply().get();
                        out.writeUTF(reply.answer().name());
                        out.writeInt(reply.total());
                        out.writeInt(reply.villagers().size());
                        for(var actor:reply.villagers())uuid(out,actor);
                        if(observation)CellCodec.write(out,reply.observation().orElseThrow());
                        if(inventory)InventoryCodec.write(out,reply.inventory().orElseThrow());
                    }
                }else if(extended){
                    var last=end.last();
                    out.writeUTF(last.map(x->x.getClass().getSimpleName()).orElse(""));
                    out.writeUTF(last.map(Object::toString).orElse(""));
                    var effects=end.effects();
                    out.writeUTF(effects.certainty().name());
                    out.writeInt(effects.confirmed());out.writeInt(effects.remaining());
                    out.writeInt(effects.receipts().size());
                    for(var id:effects.receipts())uuid(out,id);
                }
            }
        }
        return buf.toByteArray();
    }
    static void writeStages(DataOutputStream out,List<Stage> stages)throws IOException{
        out.writeInt(stages.size());
        for(var stage:stages){
            out.writeUTF(stage.owner().name());out.writeUTF(stage.binding().name());out.writeLong(stage.sequence());
            out.writeUTF(stage.code());uuid(out,stage.evidence());uuid(out,stage.predecessor());uuid(out,stage.output());
            out.writeInt(stage.version());out.writeLong(stage.ticks());out.writeBoolean(stage.previewOnly());
        }
    }
    static List<Stage> readStages(DataInputStream in)throws IOException{
        int count=in.readInt();
        if(count<0 || count>7)throw new IOException("stage count");
        var stages=new ArrayList<Stage>(count);
        for(int i=0;i<count;i++)stages.add(new Stage(Component.valueOf(in.readUTF()),Binding.valueOf(in.readUTF()),
            in.readLong(),in.readUTF(),uuid(in),uuid(in),uuid(in),in.readInt(),in.readLong(),in.readBoolean()));
        return stages;
    }
    private static byte[] sealed(Path path)throws Exception{return sealed(path,MAX_BYTES);}
    private static byte[] sealed(Path path,int limit)throws Exception{
        byte[] all;
        try{
            var attrs=Files.readAttributes(path,java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            all=attrs.isRegularFile() && attrs.size()<=limit?Files.readAllBytes(path):null;
        }catch(NoSuchFileException absent){
            throw new IOException("missing stored data",absent);
        }catch(IOException failure){
            // Only failed physical I/O is retryable. Decode and integrity failures
            // below this boundary must never be mistaken for a temporary outage.
            throw (FileSystemException)new FileSystemException(path.toString()).initCause(failure);
        }
        if(all==null || all.length<=32 || all.length>limit)throw new IOException();
        byte[] payload=Arrays.copyOf(all,all.length-32);
        if(!MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(payload),
            Arrays.copyOfRange(all,payload.length,all.length)))throw new IOException();
        return payload;
    }
    private static void validateLearning(Snapshot row) throws IOException {
        var status = row.status();
        if (!canonical(row.scope()) || row.revision() != 2 || row.epoch() < 0 || row.generation() < 1
            || status.remaining() < 0 || status.remaining() > 24_400 || status.stages().size() != 4
            || status.reply().isPresent() || status.motion().isPresent() || status.harvest().isPresent()
            || status.pickup().isPresent() || status.deposit().isPresent() || status.delivery().isPresent()) {
            throw new IOException("learning settlement shape");
        }
        var owners = List.of(Component.Domain, Component.Knowledge, Component.Resolver, Component.Research);
        var previous = status.trace();
        var outputs = new HashSet<UUID>();
        outputs.add(previous);
        var reason = status.terminal().orElseThrow().reason();
        for (int i = 0; i < owners.size(); i++) {
            var step = status.stages().get(i);
            String code = i < 3 ? "command" : reason == Reason.UNSUPPORTED_PRIMITIVE
                ? "CANDIDATE_CHECKED" : "LEARNING_STOPPED";
            if (step.owner() != owners.get(i) || step.binding() != Binding.REAL || step.sequence() != i + 1
                || !code.equals(step.code()) || step.version() != 2 || step.previewOnly()
                || !previous.equals(step.predecessor()) || !outputs.add(step.output()) || step.evidence() == null) {
                throw new IOException("learning settlement lineage");
            }
            previous = step.output();
        }
        if (!status.equals(Lifecycle.learning(status.run(), status.trace(), status.stages(), status.remaining(), reason))) {
            throw new IOException("invalid learning settlement result");
        }
    }

    private static void validate(Snapshot row)throws IOException{
        if (learningResult(row.status())) {
            validateLearning(row);
            return;
        }
        if(row.status().delivery().isPresent()){
            var status=row.status();
            var result=status.delivery().orElseThrow();
            boolean live=result.live().isPresent();
            var expected=live?Lifecycle.liveDelivery(status.run(),status.trace(),status.stages(),result,
                status.terminal().orElseThrow().reason()):Lifecycle.recoveredDelivery(status.run(),status.trace(),result);
            if(!canonical(row.scope()) || row.revision()!=2 || row.epoch()<(live?0:1) || row.generation()<(live?1:2) ||
                !status.equals(expected))throw new IOException("invalid delivery settlement projection");
            return;
        }
        MotionCodec.validate(row);
        var status=row.status();
        if(status.deposit().isPresent())DepositCodec.validate(row);
        else HarvestCodec.validate(row);
        if(status.stages().size()>7 || status.remaining()<0 || status.remaining()>400 ||
                row.epoch()<0 || row.generation()<1)throw new IOException();
        var previous=status.trace();
        Set<UUID> outputs=new HashSet<>();
        outputs.add(previous);
        boolean command=commandResult(status);
        if(command){
            if(!canonical(row.scope()) || row.revision()!=2 || status.phase()!=Phase.CLOSED ||
                    status.terminal().isEmpty() || status.stages().isEmpty() || status.stages().size()>5)
                throw new IOException("command shape");
            if(status.reply().isPresent()){
                var reply=status.reply().get();
                boolean metadata=reply.answer()==Answer.CATALOG || reply.answer()==Answer.INFERENCE_UNAVAILABLE;
                boolean resolution=reply.answer().name().startsWith("LOOKUP_");
                int count=status.stages().size();
                int expected=resolution || reply.answer()==Answer.CELL_NO_MODEL?3:metadata?2:1;
                if(MotionCodec.movement(reply.answer()) || HarvestCodec.harvest(reply.answer()) ||
                    PickupCodec.pickup(reply.answer()))expected=5;
                if(reply.answer()==Answer.CELL_REFUSED)expected=count==4?4:5;
                if(reply.answer()==Answer.INVENTORY_REFUSED)expected=5;
                if(DepositCodec.answers(reply.answer())){
                    if(status.deposit().isEmpty())throw new IOException("missing deposit evidence");
                    expected=5;
                }
                if(reply.inventory().isPresent()){
                    expected=5;
                    var inventory=reply.inventory().get();
                    if(!row.scope().equals(inventory.scope()) || row.epoch()!=inventory.epoch() ||
                        row.generation()!=inventory.generation() || !status.run().equals(inventory.run()) ||
                        status.remaining()!=inventory.deadline()-inventory.tick() || count!=5 ||
                        status.stages().getLast().ticks()!=400-status.remaining() ||
                        status.stages().get(3).owner()!=Component.Research ||
                        status.motion().isPresent() || status.harvest().isPresent())
                        throw new IOException("unbound inventory observation");
                }
                if(reply.observation().isPresent()){
                    expected=5;
                    var cell=reply.observation().get();
                    if(!row.scope().equals(cell.key().scope()) || row.epoch()!=cell.epoch() ||
                        row.generation()!=cell.generation() || !status.run().equals(cell.run()) ||
                        status.remaining()!=cell.deadline()-cell.tick() || count!=5 ||
                        status.stages().getLast().ticks()!=400-status.remaining() ||
                        cell.trial() && status.stages().get(3).owner()!=Component.Research)
                        throw new IOException("unbound observation");
                }
                var base=Lifecycle.command(status.run(),status.trace(),status.stages(),status.remaining(),reply);
                if(reply.total()>MAX_RUNS || count!=expected ||
                        !status.equals(DepositCodec.bind(base,status)))
                    throw new IOException("command answer");
            }else{
                var end=status.terminal().get();
                if(!Set.of(Shell.FAILED,Shell.INTERRUPTED,Shell.CANCELLED).contains(end.shell()) ||
                        status.pickup().isEmpty() && !end.effects().equals(Lifecycle.NONE) ||
                        end.last().isPresent())throw new IOException("command stop");
            }
        }else if(status.terminal().filter(t->t.shell()==Shell.ANSWERED).isPresent())throw new IOException("missing reply");
        var binding=command?Binding.REAL:row.scope().mode()==Mode.SIMULATION?Binding.SIMULATED:Binding.UNAVAILABLE;
        int sequence=0;
        for(var step:status.stages()){
            if(step.sequence()!=++sequence || step.version()!=(command?2:1) || step.binding()!=binding ||
                    command && (step.previewOnly() || !"command".equals(step.code()) ||
                        switch(sequence){
                            case 1 -> step.owner()!=Component.Domain;
                            case 2 -> step.owner()!=Component.Knowledge;
                            case 3 -> step.owner()!=Component.Resolver;
                            case 4 -> step.owner()!=Component.Research && step.owner()!=Component.Coordination;
                            default -> step.owner()!=Component.Execution;
                        }) ||
                    !previous.equals(step.predecessor()) || !outputs.add(step.output()))throw new IOException();
            previous=step.output();
        }
        if(status.terminal().isEmpty()){
            if(status.phase()==Phase.PENDING && !status.stages().isEmpty())throw new IOException();
            return;
        }
        var end=status.terminal().get();
        var effects=end.effects();
        // The codec derives attribution from the final verified stage.
        var last=status.stages().isEmpty()?null:status.stages().getLast();
        if(!end.owner().equals(Optional.ofNullable(last==null?null:last.owner())) ||
                end.binding()!=(last==null?Binding.REAL:last.binding()))throw new IOException("effect owner");
        if(end.shell()==Shell.REAL_COMPLETE || effects.confirmed()<0 || effects.remaining()<0 ||
                effects.receipts().size()>MAX_BYTES/16 ||
                new HashSet<>(effects.receipts()).size()!=effects.receipts().size() ||
                (end.last().isPresent() || !effects.equals(Lifecycle.NONE) &&
                    !(effects.certainty()==Certainty.UNCERTAIN && effects.receipts().isEmpty() &&
                        effects.confirmed()==0 && effects.remaining()==0)) && status.stages().isEmpty() ||
                effects.certainty()==Certainty.UNCERTAIN && (end.shell()!=Shell.INTERRUPTED ||
                    end.reason()!=Reason.INTERRUPTED || end.last().isPresent()))throw new IOException();
    }
    private static Snapshot decode(Path path)throws Exception{
        return decode(path,sealed(path));
    }
    private static Snapshot decode(Path path,byte[] data)throws Exception{
        try(var in=new DataInputStream(new ByteArrayInputStream(data))){
            int version=in.readInt();
            boolean inventory=version==INVENTORY_RESULT_VERSION;
            boolean learned = version == LEARNING_SETTLEMENT_VERSION;
            boolean live=version==DELIVERY_LIVE_VERSION || version==LEARNED_DELIVERY_VERSION || version==LEARNED_WORK_VERSION;
            boolean recoveredLearned=version==LEARNED_RECOVERY_VERSION;
            boolean delivery=live || recoveredLearned || version==DELIVERY_RECOVERY_VERSION;
            boolean deposit=version==DEPOSIT_VERSION;
            boolean collection=version==11 || deposit;
            boolean harvest=version==10 || collection;
            boolean bounded=version==9;
            boolean motion=version==8 || bounded;
            if(motion || harvest)version=in.readInt();
            if(inventory || delivery || learned)version=6;
            if(version<1 || version>7)throw new UnsupportedOperationException();
            var scope=new Scope(uuid(in),uuid(in),uuid(in),Mode.valueOf(in.readUTF()));
            long epoch=in.readLong(), generation=in.readLong(),revision=in.readLong();
            var id=uuid(in);var trace=uuid(in);long left=in.readLong();
            var crop=harvest?HarvestCodec.read(in,scope,id,trace):null;
            if(harvest && collection!=crop.ticket().collecting())throw new IOException("collection version");
            var pickup=collection?PickupCodec.read(in,crop):null;
            var transfer=deposit?DepositCodec.read(in,pickup):null;
            var report=motion?MotionCodec.read(in,scope,id,trace,bounded):null;
            if(path!=null && !path.getFileName().toString().equals(id+".run"))throw new IOException();
            var stages=readStages(in);
            var terminal=in.readBoolean()?Lifecycle.end(Shell.valueOf(in.readUTF()),Reason.valueOf(in.readUTF()),stages):null;
            if(version==3 && (!stages.isEmpty() || terminal!=null && terminal.shell()!=Shell.INTERRUPTED))
                throw new IOException("invalid intent");
            if(version==2 || version==3 && terminal!=null){
                if(terminal==null || version==2 && stages.isEmpty())throw new IOException();
                String family=in.readUTF(),name=in.readUTF();
                Outcome last=switch(family){
                    case "" -> null;
                    case "Route" -> Route.valueOf(name);
                    case "ResearchEnd" -> ResearchEnd.valueOf(name);
                    case "End" -> End.valueOf(name);
                    default -> throw new IOException("unknown outcome");
                };
                var certainty=Certainty.valueOf(in.readUTF());
                if(version==3 && certainty!=Certainty.UNCERTAIN)throw new IOException();
                int confirmed=in.readInt(),remaining=in.readInt(),n=in.readInt();
                if(n<0 || n>in.available()/16 || confirmed<0 || remaining<0)throw new IOException();
                List<UUID> receipts=new ArrayList<>();
                for(int i=0;i<n;i++)receipts.add(uuid(in));
                terminal=new Terminal(terminal.shell(),Optional.ofNullable(last),terminal.reason(),
                    terminal.owner(),terminal.binding(),new Effects(certainty,confirmed,remaining,receipts));
            }
            var open=version>=4?Phase.RECONCILING:version==3?Phase.PENDING:Phase.ACTIVE;
            var status=Lifecycle.transition(id,trace,terminal==null?open:Phase.CLOSED,stages,left,terminal);
            if(delivery){
                if(terminal==null)throw new IOException("absent delivery terminal");
                var saved=DeliveryJournal.readRecovered(in,live,recoveredLearned);
                status=live?Lifecycle.liveDelivery(id,trace,stages,saved,terminal.reason()):
                    Lifecycle.recoveredDelivery(id,trace,saved);
                var result=status.terminal().orElseThrow();
                if(left!=status.remaining() || !stages.equals(status.stages()) ||
                    terminal.shell()!=result.shell() || terminal.reason()!=result.reason())
                    throw new IOException("invalid delivery settlement terminal");
            } else if (learned) {
                if (terminal == null || in.readBoolean()) throw new IOException("missing learning settlement");
                status = Lifecycle.learning(id, trace, stages, left, terminal.reason());
                if (terminal.shell() != status.terminal().orElseThrow().shell() || left != status.remaining()) {
                    throw new IOException("invalid learning terminal");
                }
            }else if(version>=6 && in.readBoolean()){
                var answer=Answer.valueOf(in.readUTF());
                int total=in.readInt(),n=in.readInt();
                if(n<0 || n>16)throw new IOException("command count");
                var list=new ArrayList<UUID>(n);
                for(int i=0;i<n;i++)list.add(uuid(in));
                status=Lifecycle.command(id,trace,stages,left,new CommandReply(answer,list,total,
                    version==7?Optional.of(CellCodec.read(in)):Optional.empty(),
                    inventory?Optional.of(InventoryCodec.read(in)):Optional.empty()));
                if(!status.terminal().orElseThrow().equals(terminal))throw new IOException("command terminal");
            }
            if(in.available()!=0 || !delivery && (version>=6)!=commandResult(status) ||
                (version==7)!=status.reply().flatMap(CommandReply::observation).isPresent() ||
                inventory!=status.reply().flatMap(CommandReply::inventory).isPresent())throw new IOException();
            if(version==5){
                if(!Lifecycle.refused(status) || revision!=(terminal==null?0:1))
                    throw new IOException("invalid preparation");
            }else if(version==4){
                if(!Lifecycle.refused(status) || revision!=2 && !(revision==3 && terminal!=null))
                    throw new IOException("invalid refusal");
            }else if(revision!=(terminal==null?1:2))throw new IOException();
            if(transfer!=null)status=Lifecycle.attach(status,transfer);
            else if(pickup!=null)status=Lifecycle.attach(status,pickup);
            else if(harvest)status=Lifecycle.attach(status,crop);
            if(motion)status=Lifecycle.attach(status,report);
            var row=new Snapshot(scope,epoch,generation,revision,status);
            validate(row);
            if((motion || harvest || version==7 || inventory || delivery) && !Arrays.equals(data,encode(row)))
                throw new IOException("noncanonical observation");
            return row;
        }
    }
    private static long revision(FileChannel channel)throws IOException{
        if(channel.size()==0)return 0;
        if(channel.size()!=Long.BYTES)throw new IOException("invalid revision");
        var bytes=ByteBuffer.allocate(Long.BYTES);
        channel.position(0);
        while(bytes.hasRemaining())if(channel.read(bytes)<0)throw new IOException("invalid revision");
        return bytes.flip().getLong();
    }
    private ReadResult failed(ReadState state,Reason reason){
        return new ReadResult(List.of(),-1,Optional.of(reason),Math.max(0,generation),state);
    }
    // Order of acknowledged publications, oldest first. Snapshots without an index
    // (older worlds or a cut before acknowledgement) are still read and validated.
    private LinkedHashSet<UUID> legacyIndex()throws Exception{
        var ids=new LinkedHashSet<UUID>();
        Path index=root.resolve("retained");
        if(Files.notExists(index,LinkOption.NOFOLLOW_LINKS))return ids;
        try(var in=new DataInputStream(new ByteArrayInputStream(sealed(index,MAX_RUNS*16+36)))){
            if(in.readInt()!=1)throw new IOException("unknown inventory");
            while(in.available()>0)if(!ids.add(uuid(in)))throw new IOException("duplicate run");
        }
        return ids;
    }
    private void save(Set<UUID> ids)throws Exception{
        if(ids.size()>MAX_RUNS)throw new IOException("inventory capacity");
        // A close changes the last-write order even if membership is unchanged.
        var buf=ByteBuffer.allocate(Integer.BYTES+16*ids.size()).putInt(1);
        for(var id:ids)buf.putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
        publish(root.resolve("retained"),buf.array());
    }
    // Two fixed-size, zero-stage records plus a terminal fit the original allowance.
    private static final byte START=1, ARM=2, SETTLE=3, LEGACY=4, REFUSE=5, PREPARE=6, ACCEPT=7, MEMBER=8, METHOD=9, PICKUP=10, DEPOSIT=11;
    private static final byte DELIVERY_PROGRESS = 12, RECOVERY_WITH_CUSTODY = 13, DELIVERY_RECOVERY = 14;
    private static final byte DELIVERY_LIVE_SETTLEMENT = 15, LEARNING_PROGRESS = 16, MODEL_INTENT = 17, MODEL_RESULT = 18, LEARNING_SETTLEMENT = 19, LEARNED_TRIAL = 20, LEARNED_OPERATION = 21, LEARNED_DELIVERY = 22, LEARNED_ARTIFACT = 23;
    private static final byte LEARNED_WORK = 24, LEARNED_WORK_DELIVERY = 25, LEARNED_ROUTE = 26, LEARNED_DEFECT = 27;
    private static final int DELIVERY_RECOVERY_VERSION = 14, DELIVERY_LIVE_VERSION = 15, LEARNING_SETTLEMENT_VERSION = 16, LEARNED_DELIVERY_VERSION = 17;
    private static final int LEARNED_WORK_VERSION = 18, LEARNED_RECOVERY_VERSION = 19;
    private static final byte LEARNED_RECOVERY = 28;
    private static final long LOG_LIMIT=2L*MAX_RUNS*MAX_BYTES;
    private record Receipt(UUID world,Mode mode,UUID id){}
    private record Head(long revision,Scope scope,UUID trace,long epoch,long generation,Phase phase,
            boolean refused,byte[] fingerprint,Status answer,cc.execution.movement.Contract.Ticket intent,
            cc.execution.harvest.Contract.Ticket crop,cc.execution.pickup.Contract.Ticket pickup,
            cc.execution.deposit.Contract.TransferTicket deposit,cc.contract.Lookup.Key teaching){}
    // A host lookup must never touch the filesystem or observe the worker's
    // tentative Book. Replace membership and corrected opening answers together.
    // Between replacements the same single writer updates only published rows.
    private record Window(UUID world,Mode mode,Set<UUID> ids){
        boolean includes(Scope scope){return world.equals(scope.world()) && mode==scope.mode();}
    }
    private static boolean canonical(Scope scope){
        return scope.equals(cc.platform.Context.scope(
            new PrincipalSource(scope.world(),scope.principal(),0,Host.SERVER),Mode.PRODUCTION));
    }
    private record Actor(UUID world,Mode mode,UUID villager){
        Actor(Scope scope,UUID villager){this(scope.world(),scope.mode(),villager);}
    }
    // A registration has its own lifetime. When its first settlement ages out,
    // replace that event in order with just the enduring, attributed fact.
    private record Registration(Scope scope,UUID villager,UUID firstRun){
        static Registration enrollment(Snapshot row){
            var reply=row.status().reply().orElse(null);
            return reply!=null && reply.answer()==Answer.ENROLLED
                ?new Registration(row.scope(),reply.villagers().getFirst(),row.status().run()):null;
        }
        Actor actor(){return new Actor(scope,villager);}
        Change checkpoint()throws IOException{
            var bytes=new ByteArrayOutputStream();
            try(var out=new DataOutputStream(bytes)){
                out.writeInt(1);
                uuid(out,scope.world());uuid(out,scope.principal());uuid(out,scope.domain());
                out.writeUTF(scope.mode().name());
                uuid(out,villager);uuid(out,firstRun);
            }
            return new Change(MEMBER,bytes.toByteArray(),null);
        }
        static Registration read(byte[] payload)throws IOException{
            try(var in=new DataInputStream(new ByteArrayInputStream(payload))){
                if(in.readInt()!=1)throw new UnsupportedOperationException("registration version");
                var scope=new Scope(uuid(in),uuid(in),uuid(in),Mode.valueOf(in.readUTF()));
                var record=new Registration(scope,uuid(in),uuid(in));
                if(in.available()!=0 || !canonical(scope))throw new IOException("registration");
                return record;
            }
        }
    }
    private static final CommandReply EMPTY_LIST=new CommandReply(Answer.CITIZENS);
    private record Roster(Map<Actor,Registration> members,Map<Scope,CommandReply> lists){}
    public CommandReply citizens(Scope scope){
        var view=published;
        if(view==null)throw new IllegalStateException("unverified roster");
        return view.roster().lists().getOrDefault(scope,EMPTY_LIST);
    }
    public boolean eligible(Scope scope,UUID villager){
        var view=published;
        if(view==null || !canonical(scope))return false;
        var members=view.roster().members();
        var known=members.get(new Actor(scope,villager));
        return known==null?members.size()<MAX_RUNS:known.scope().equals(scope);
    }
    private record Published(ConcurrentMap<UUID,Head> heads,Window window,
            int count,Set<UUID> held,Roster roster,Cells.Index methods,Map<UUID,DeliveryProgress> deliveries,
            Map<cc.contract.Lookup.Key, State> learnedMethods,
            Map<UUID,DeliveryProgress.Recovered> learnedOpen, Map<UUID,Boundary> boundaries)
            implements Lifecycle.Reservations {
        public boolean includes(UUID run){return held.contains(run);}
        public boolean reserved(Status status){
            if(status.phase()!=Phase.CLOSED)return true;
            // While saturated, retain the existing fences even when the
            // hot view has no room for the entire set of protected IDs.
            var head=heads.get(status.run());
            if(head==null || window!=null && !window.includes(head.scope()))return false;
            if(head.phase()!=Phase.CLOSED)return true;
            return !head.refused() && Lifecycle.reserved(head.answer()==null?status:head.answer());
        }
    }
    private volatile Published published;
    private volatile Window watched;
    private void publishView(){
        publishView(new ConcurrentHashMap<>(book.heads));
    }
    private void publishView(ConcurrentMap<UUID,Head> heads){
        // Only the worker needs the full set. Above the admission limit
        // the count alone is decisive, even for a private handoff.
        var held=book.held;
        published=new Published(heads,book.watched,held.size(),held.size()>64?Set.of():Set.copyOf(held),
            book.roster(),book.index(),book.deliveryView(),book.learnedMethods(),book.learnedOpenView(),
            book.boundaryView());
    }
    // A Driver may forward prepare and delay or lose its acknowledgement.
    // Pair the binding with the actual writer before it can retire any rows.
    // Only the writer can supply the view, and only once for this binding.
    public static final class Lookup implements Lifecycle.Retention {
        private final AtomicReference<FileStore> owner;
        public Lookup(FileStore direct){owner=new AtomicReference<>(direct);}
        public AtomicBoolean withdrawal(){
            return owner.get()==null ? new Withdrawal(this) : new AtomicBoolean();
        }
        private Window window;
        public void watch(UUID world,Mode mode,Set<UUID> ids){
            window=new Window(world,mode,Set.copyOf(ids));
            var files=owner.get();
            if(files!=null)files.watched=window;
        }
        private void bind(FileStore files){
            if(owner.compareAndSet(null,files))files.watched=window;
        }
        public Lifecycle.Reservations reservations(){
            var files=owner.get();
            var view=files==null?null:files.published;
            return view==null ? Lifecycle::reserved : view;
        }
        public Status current(Scope scope,Status status){
            var files=owner.get();
            return status.phase()!=Phase.CLOSED || files==null ? status : files.currentClosure(scope,status);
        }
    }
    private static final class Withdrawal extends AtomicBoolean {
        private static final long serialVersionUID=1L;
        private final Lookup lookup;
        Withdrawal(Lookup lookup){this.lookup=lookup;}
    }
    private Status currentClosure(Scope scope,Status status){
        var view=published;
        if(view==null)return status; // Still reading the unindexed world.
        var head=view.heads().get(status.run());
        if(head==null || head.phase()!=Phase.CLOSED || head.refused()
                || !head.scope().equals(scope) || !head.trace().equals(status.trace()))return null;
        return head.answer()==null?status:head.answer();
    }
    private record DeliveryOpening(Head head,DeliveryProgress progress){}
    /** Read only the verified view associated with this exact original opening. */
    private Optional<DeliveryOpening> deliveryOpening(Snapshot original){
        var view=published;
        if(view==null)return Optional.empty();
        var run=original.status().run();
        var progress=view.deliveries().get(run);
        if(progress==null)return Optional.empty();
        var head=view.heads().get(run);
        if(head==null || head.phase()!=Phase.PENDING || head.revision()!=original.revision() ||
            head.epoch()!=original.epoch() || head.generation()!=original.generation() ||
            !head.scope().equals(original.scope()) || !head.trace().equals(original.status().trace()))
            return Optional.empty();
        return Optional.of(new DeliveryOpening(head,progress));
    }
    // Only the writer inspects the journal. A later request receives no handle to the old lease.
    public enum TransferState { BLOCKED, RECHECK, FOLLOWED }
    private record Boundary(LearnedWork old, TransferChange transfer, TransferState state) {}

    public TransferState transferState(UUID run) {
        var view = published;
        var boundary = view == null ? null : view.boundaries().get(run);
        return boundary == null ? TransferState.BLOCKED : boundary.state();
    }

    public boolean matchesBoundary(UUID run, LearnedWork work, long tick,
                                   cc.execution.inventoryread.Contract.Result facts) {
        var view = published;
        if (view == null || facts == null) return false;
        var boundary = view.boundaries().get(run);
        var head = view.heads().get(run);
        if (boundary == null || boundary.state() != TransferState.RECHECK
            || head == null || head.phase() != Phase.CLOSED || head.refused()) return false;
        var old = boundary.old();
        var req = work.request();
        var grant = req.grant();
        var change = boundary.transfer();
        return head.scope().equals(req.scope()) && old.request().grant().equals(grant)
            && old.pin().equals(work.pin()) && old.admission().equals(work.admission())
            && !old.lease().equals(work.lease()) && !old.request().run().equals(req.run())
            && !old.request().trace().equals(req.trace()) && req.scope().equals(facts.scope())
            && facts.run().equals(req.run()) && facts.epoch() == req.epoch()
            && facts.generation() == req.generation() && facts.tick() == tick
            && facts.deadline() == work.executionWindow().cutoff() && facts.pin().equals(work.pin())
            && facts.actor().equals(grant.actor()) && facts.dimension().equals(grant.dimension())
            && facts.destination().equals(grant.target()) && facts.item().equals(grant.item())
            && facts.revision() >= change.revision() && change.chestAfter().equals(facts.destinationInventory())
            && change.actorAfter().actor().equals(facts.actor())
            && change.actorAfter().slots().equals(facts.actorInventory().ordered().stream()
                .map(cc.execution.inventoryread.Contract.SlotInfo::stack).toList());
    }

    public Optional<Snapshot> recoveredDelivery(Snapshot original){
        var view=published;
        var run=original.status().run();
        var learned=view==null?null:view.learnedOpen().get(run);
        if(learned!=null){
            var head=view.heads().get(run);
            if(head==null || head.refused() || head.phase()!=original.status().phase() ||
                head.phase()!=Phase.ACTIVE && head.phase()!=Phase.PENDING || head.revision()!=original.revision() ||
                head.epoch()!=original.epoch() || head.generation()!=original.generation() ||
                !head.scope().equals(original.scope()) || !head.trace().equals(original.status().trace()))
                return Optional.empty();
            return Optional.of(Book.coldRow(head,run,learned));
        }
        return deliveryOpening(original).map(open->Book.recoveryRow(open.head(),open.progress()));
    }
    public Optional<Snapshot> liveDelivery(Snapshot original,long observedTick,long settledTick,Reason reason){
        return deliveryOpening(original).flatMap(open->
            Book.liveRow(open.head(),open.progress(),observedTick,settledTick,reason));
    }
    public Optional<Snapshot> liveDelivery(Snapshot original,long settledTick,Reason reason){
        return deliveryOpening(original).flatMap(open->Book.liveRow(open.head(),open.progress(),
            Book.latestObservation(open.head(),open.progress()),settledTick,reason));
    }
    private record Change(byte kind,byte[] payload,Snapshot row){}

    private static boolean progress(byte kind) {
        return kind == DELIVERY_PROGRESS || kind == LEARNING_PROGRESS || kind == MODEL_INTENT
            || kind == MODEL_RESULT || kind == LEARNED_TRIAL || kind == LEARNED_OPERATION || kind == LEARNED_ARTIFACT
            || kind == LEARNED_WORK || kind == LEARNED_ROUTE || kind == LEARNED_DEFECT;
    }

    private sealed interface ExecutionRecord permits LearningRecord, NativeStepEvent, NativeRouteEvent, WorkEvent, DefectEvent {
        LearnedExecution.Request request();
        long position();
        byte kind();
        byte[] encode() throws IOException;
    }

    private sealed interface LearningRecord extends ExecutionRecord
            permits LearningEvent, CallEvent, ModelResultEvent, TrialEvent, ArtifactEvent {
        Learning.Attempt attempt();
        @Override default LearnedExecution.Request request() { return attempt().request(); }
    }

    private record LearningEvent(Learning.Preparation prepared, Learning.Activation active)
            implements LearningRecord {
        @Override public Learning.Attempt attempt() { return prepared.attempt(); }

        @Override public long position() { return active == null ? prepared.position() : active.position(); }

        @Override public byte kind() { return LEARNING_PROGRESS; }

        @Override public byte[] encode() throws IOException {
            var bytes = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(bytes)) {
                var attempt = attempt();
                var grant = attempt.grant();
                var limits = attempt.limits();
                var charges = prepared.charges();
                out.writeInt(attempt.repair().isPresent() ? 2 : 1);
                uuid(out, attempt.run());
                uuid(out, attempt.trace());
                uuid(out, attempt.scope().world());
                uuid(out, attempt.scope().principal());
                uuid(out, attempt.scope().domain());
                uuid(out, grant.actor());
                out.writeLong(attempt.epoch());
                out.writeLong(attempt.generation());
                out.writeLong(attempt.revision());
                out.writeInt(attempt.quantity());
                out.writeUTF(grant.dimension());
                out.writeUTF(grant.key());
                out.writeUTF(grant.crop());
                out.writeUTF(grant.item());
                out.writeUTF(grant.source());
                writePoint(out, grant.first());
                out.writeInt(grant.width());
                out.writeInt(grant.depth());
                out.writeUTF(grant.destination());
                writePoint(out, grant.target());
                out.writeLong(limits.arrival());
                out.writeInt(limits.waitTicks());
                out.writeInt(limits.learnTicks());
                out.writeInt(limits.deliveryTicks());
                out.writeLong(limits.ancestorCutoff());
                out.writeUTF(prepared.stage().name());
                uuid(out, prepared.proof());
                out.writeLong(prepared.observed());
                out.writeLong(prepared.previousCutoff());
                out.writeInt(charges.calls());
                out.writeInt(charges.inputBytes());
                out.writeInt(charges.outputBytes());
                out.writeInt(charges.remainingFixtures());
                out.writeBoolean(active != null);
                if (active != null) {
                    out.writeLong(active.entry());
                    out.writeLong(active.cutoff());
                }
                if (attempt.repair().isPresent()) {
                    var link = attempt.repair().get();
                    uuid(out, link.admission());
                    uuid(out, link.proof());
                    uuid(out, link.failure());
                    out.writeUTF(link.pin());
                    out.writeLong(link.revision());
                    uuid(out, link.prior().firstCall());
                    out.writeUTF(link.prior().digest());
                    out.writeInt(link.prior().bytes());
                    out.writeInt(link.priorInput());
                }
            }
            return bytes.toByteArray();
        }

        static LearningEvent decode(byte[] bytes) throws IOException {
            try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
                int version = in.readInt();
                if (version != 1 && version != 2) throw new UnsupportedOperationException("learning journal version");
                var run = uuid(in);
                var trace = uuid(in);
                var scope = new Scope(uuid(in), uuid(in), uuid(in), Mode.PRODUCTION);
                var actor = uuid(in);
                long epoch = in.readLong();
                long generation = in.readLong();
                long revision = in.readLong();
                int quantity = in.readInt();
                var grant = new Tasks.Grant(scope.world(), scope.principal(), actor, in.readUTF(), in.readUTF(),
                    in.readUTF(), in.readUTF(), in.readUTF(), readPoint(in), in.readInt(), in.readInt(),
                    in.readUTF(), readPoint(in));
                var limits = new Learning.Limits(in.readLong(), in.readInt(), in.readInt(), in.readInt(), in.readLong());
                var stage = Learning.Stage.valueOf(in.readUTF());
                var proof = uuid(in);
                long observed = in.readLong();
                long cutoff = in.readLong();
                var charges = new Learning.Charges(in.readInt(), in.readInt(), in.readInt(), in.readInt());
                boolean activated = in.readBoolean();
                long entry = activated ? in.readLong() : 0, end = activated ? in.readLong() : 0;
                var repair = version == 1 ? Optional.<Learning.Repair>empty() : Optional.of(new Learning.Repair(
                    uuid(in), uuid(in), uuid(in), in.readUTF(), in.readLong(),
                    new Learning.Rejection(uuid(in), in.readUTF(), in.readInt()), in.readInt()));
                var attempt = new Learning.Attempt(scope, run, trace, epoch, generation, revision, grant, quantity, limits, repair);
                var prepared = new Learning.Preparation(attempt, stage, proof, observed, cutoff, charges);
                var active = activated ? new Learning.Activation(prepared, entry, end) : null;
                if (in.read() != -1) throw new IOException("trailing learning evidence");
                return new LearningEvent(prepared, active);
            }
        }

        private static void writePoint(DataOutputStream out, Tasks.Point point) throws IOException {
            out.writeInt(point.x());
            out.writeInt(point.y());
            out.writeInt(point.z());
        }

        private static Tasks.Point readPoint(DataInputStream in) throws IOException {
            return new Tasks.Point(in.readInt(), in.readInt(), in.readInt());
        }
    }
    private record CallEvent(Learning.Call call) implements LearningRecord {
        @Override public Learning.Attempt attempt() { return call.attempt(); }
        @Override public long position() { return call.position(); }
        @Override public byte kind() { return MODEL_INTENT; }

        @Override public byte[] encode() throws IOException {
            var prepared = call.window();
            var source = new LearningEvent(prepared.preparation(), prepared).encode();
            var bytes = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(bytes)) {
                switch (call.format()) {
                    case SEQUENTIAL -> out.writeInt(1);
                    case SHARED_TRIP -> {
                        out.writeInt(2);
                        out.writeUTF("shared-trip");
                    }
                    case SINGLE_RETURN -> {
                        out.writeInt(3);
                        out.writeUTF("single-return");
                    }
                }
                out.writeInt(source.length);
                out.write(source);
                uuid(out, call.id());
                out.writeInt(call.number());
                out.writeLong(call.observed());
                out.writeInt(call.inputBytes());
                out.writeUTF(call.inputDigest());
                if (call.rejected().isPresent()) {
                    var rejection = call.rejected().orElseThrow();
                    uuid(out, rejection.firstCall());
                    out.writeUTF(rejection.digest());
                    out.writeInt(rejection.bytes());
                }
            }
            return bytes.toByteArray();
        }

        static CallEvent decode(byte[] bytes) throws IOException {
            try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
                var format = switch (in.readInt()) {
                    case 1 -> Format.SEQUENTIAL;
                    case 2 -> {
                        if (!"shared-trip".equals(in.readUTF())) throw new IOException("unrecognized procedure format");
                        yield Format.SHARED_TRIP;
                    }
                    case 3 -> {
                        if (!"single-return".equals(in.readUTF())) throw new IOException("unrecognized route procedure");
                        yield Format.SINGLE_RETURN;
                    }
                    default -> throw new UnsupportedOperationException("model intent version");
                };
                int size = in.readInt();
                if (size < 1 || size > bytes.length - 8) throw new IOException("model window size");
                var active = LearningEvent.decode(in.readNBytes(size)).active();
                if (active == null) throw new IOException("model intent without activation");
                var id = uuid(in);
                int number = in.readInt();
                long observed = in.readLong();
                int inputBytes = in.readInt();
                String digest = in.readUTF();
                var rejection = number == 2 ? Optional.of(new Learning.Rejection(uuid(in), in.readUTF(), in.readInt()))
                    : Optional.<Learning.Rejection>empty();
                if (in.read() != -1) throw new IOException("trailing model intent");
                return new CallEvent(new Learning.Call(active, id, number, observed, inputBytes, digest, rejection, format));
            }
        }
    }

    private record ModelResultEvent(Learning.Result result) implements LearningRecord {
        @Override public Learning.Attempt attempt() { return result.call().attempt(); }
        @Override public long position() { return result.position(); }
        @Override public byte kind() { return MODEL_RESULT; }

        @Override public byte[] encode() throws IOException {
            var source = new CallEvent(result.call()).encode();
            var bytes = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(bytes)) {
                out.writeInt(1);
                out.writeInt(source.length);
                out.write(source);
                uuid(out, result.proof());
                out.writeLong(result.observed());
                out.writeUTF(result.response());
                out.writeBoolean(result.checked());
                var charges = result.charges();
                out.writeInt(charges.calls());
                out.writeInt(charges.inputBytes());
                out.writeInt(charges.outputBytes());
                out.writeInt(charges.remainingFixtures());
            }
            return bytes.toByteArray();
        }

        static ModelResultEvent decode(byte[] bytes) throws IOException {
            try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
                if (in.readInt() != 1) throw new UnsupportedOperationException("model result version");
                int size = in.readInt();
                if (size < 1 || size > bytes.length - 8) throw new IOException("model intent size");
                var call = CallEvent.decode(in.readNBytes(size)).call();
                var proof = uuid(in);
                long observed = in.readLong();
                var response = in.readUTF();
                boolean checked = in.readBoolean();
                var charges = new Learning.Charges(in.readInt(), in.readInt(), in.readInt(), in.readInt());
                if (in.read() != -1) throw new IOException("trailing model result");
                return new ModelResultEvent(new Learning.Result(call, proof, observed, response, checked, charges));
            }
        }
    }

    private record TrialEvent(Learning.Trial trial) implements LearningRecord {
        @Override public Learning.Attempt attempt() { return trial.attempt(); }
        @Override public long position() { return trial.position(); }
        @Override public byte kind() { return LEARNED_TRIAL; }

        @Override public byte[] encode() throws IOException {
            var active = trial.activation();
            var window = new LearningEvent(active.preparation(), active).encode();
            var bytes = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(bytes)) {
                out.writeInt(1);
                out.writeInt(window.length);
                out.write(window);
                uuid(out, trial.lease());
                out.writeUTF(trial.responseDigest());
                out.writeLong(trial.observed());
            }
            return bytes.toByteArray();
        }

        static TrialEvent decode(byte[] bytes) throws IOException {
            try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
                if (in.readInt() != 1) throw new UnsupportedOperationException("learned trial version");
                int size = in.readInt();
                if (size < 1 || size > bytes.length - 8) throw new IOException("learned trial window size");
                var active = LearningEvent.decode(in.readNBytes(size)).active();
                if (active == null) throw new IOException("learned trial window is not active");
                var result = new TrialEvent(new Learning.Trial(active, uuid(in), in.readUTF(), in.readLong()));
                if (in.read() != -1) throw new IOException("trailing learned trial");
                return result;
            }
        }
    }

    private record NativeStepEvent(LearnedExecution execution, LearnedTrialJournal.Step step) implements ExecutionRecord {
        @Override public LearnedExecution.Request request() { return execution.request(); }
        @Override public long position() { return step.position(); }
        @Override public byte kind() { return LEARNED_OPERATION; }

        @Override public byte[] encode() throws IOException {
            return LearnedTrialJournal.encode(execution, step);
        }

        List<Receipt> reservations() {
            var scope = request().scope();
            if (step instanceof LearnedTrialJournal.Arm arm) {
                return List.of(new Receipt(scope.world(), scope.mode(), arm.value().identity()));
            }
            if (step instanceof LearnedTrialJournal.Report report
                && report.value().evidence() instanceof LearnedTrial.Harvest harvest
                && harvest.report().change().isPresent()) {
                return harvest.report().change().orElseThrow().drops().stream()
                    .map(drop -> new Receipt(scope.world(), scope.mode(), drop.entity())).toList();
            }
            return List.of();
        }
    }

    private record NativeRouteEvent(LearnedExecution execution, BatchRoute.SingleReturn route) implements ExecutionRecord {
        @Override public LearnedExecution.Request request() { return execution.request(); }
        @Override public long position() { return route.position(); }
        @Override public byte kind() { return LEARNED_ROUTE; }

        @Override public byte[] encode() throws IOException {
            return LearnedTrialJournal.encodeSingleReturn(execution, route);
        }
    }

    private record WorkEvent(LearnedWork work) implements ExecutionRecord {
        @Override public LearnedExecution.Request request() { return work.request(); }
        @Override public long position() { return work.position(); }
        @Override public byte kind() { return LEARNED_WORK; }

        @Override public byte[] encode() throws IOException {
            var buffer = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(buffer)) {
                var request = request();
                var scope = request.scope();
                var grant = request.grant();
                out.writeInt(1);
                uuid(out, request.run());
                uuid(out, request.trace());
                uuid(out, scope.world());
                uuid(out, scope.principal());
                uuid(out, scope.domain());
                uuid(out, grant.actor());
                out.writeLong(request.epoch());
                out.writeLong(request.generation());
                out.writeLong(request.revision());
                out.writeInt(request.quantity());
                out.writeUTF(grant.dimension());
                out.writeUTF(grant.key());
                out.writeUTF(grant.crop());
                out.writeUTF(grant.item());
                out.writeUTF(grant.source());
                LearningEvent.writePoint(out, grant.first());
                out.writeInt(grant.width());
                out.writeInt(grant.depth());
                out.writeUTF(grant.destination());
                LearningEvent.writePoint(out, grant.target());
                out.writeLong(work.executionWindow().entry());
                out.writeLong(work.executionWindow().cutoff());
                uuid(out, work.lease());
                uuid(out, work.proof());
                out.writeLong(work.observed());
                out.writeUTF(work.responseDigest());
                out.writeUTF(work.pin());
                uuid(out, work.admission());
                out.writeLong(work.catalogRevision());
            }
            return buffer.toByteArray();
        }

        private static UUID run(DataInputStream in) throws IOException {
            if (in.readInt() != 1) throw new IOException("ordinary learned claim version");
            return uuid(in);
        }

        static UUID origin(byte[] bytes) throws IOException {
            try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
                return run(in);
            }
        }

        static WorkEvent decode(byte[] bytes) throws IOException {
            try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
                var run = run(in);
                var trace = uuid(in);
                var scope = new Scope(uuid(in), uuid(in), uuid(in), Mode.PRODUCTION);
                var actor = uuid(in);
                long epoch = in.readLong(), generation = in.readLong(), revision = in.readLong();
                int quantity = in.readInt();
                var grant = new Tasks.Grant(scope.world(), scope.principal(), actor, in.readUTF(), in.readUTF(),
                    in.readUTF(), in.readUTF(), in.readUTF(), LearningEvent.readPoint(in), in.readInt(), in.readInt(), in.readUTF(), LearningEvent.readPoint(in));
                var request = new LearnedExecution.Request(scope, run, trace, epoch, generation, revision, grant, quantity);
                var window = new LearnedExecution.Window(request, in.readLong(), in.readLong(), Optional.empty());
                var work = new LearnedWork(window, uuid(in), uuid(in), in.readLong(), in.readUTF(), in.readUTF(),
                    uuid(in), in.readLong());
                if (in.read() != -1) throw new IOException("trailing ordinary learned claim");
                return new WorkEvent(work);
            }
        }
    }

    /** Separate append-only disposition. The embedded work describes the
     * authorized request without opening an execution or advancing its cursor. */
    private record DefectEvent(Defect defect) implements ExecutionRecord {
        @Override public LearnedExecution.Request request() { return defect.work().request(); }
        @Override public long position() { return 525; }
        @Override public byte kind() { return LEARNED_DEFECT; }

        @Override public byte[] encode() throws IOException {
            var buffer = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(buffer)) {
                out.writeInt(1);
                uuid(out, defect.checkedProof());
                out.writeLong(defect.observed());
                out.writeLong(defect.worldRevision());
                out.writeInt(defect.mature());
                out.writeInt(defect.space());
                out.writeInt(defect.carrying());
                out.writeInt(defect.ceiling());
                out.write(new WorkEvent(defect.work()).encode());
            }
            return buffer.toByteArray();
        }

        static DefectEvent decode(byte[] bytes) throws IOException {
            try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
                if (in.readInt() != 1) throw new IOException("learned disposition version");
                var proof = uuid(in);
                long observed = in.readLong(), revision = in.readLong();
                int mature = in.readInt(), space = in.readInt(), carrying = in.readInt(), maximum = in.readInt();
                var work = WorkEvent.decode(in.readAllBytes()).work();
                return new DefectEvent(new Defect(work, proof, observed, revision, mature, space, carrying, maximum));
            }
        }
    }

    private record ArtifactEvent(LearnedArtifact.Offer offer) implements LearningRecord {
        @Override public Learning.Attempt attempt() { return offer.trial().attempt(); }
        @Override public long position() { return 524; }
        @Override public byte kind() { return LEARNED_ARTIFACT; }

        @Override public byte[] encode() throws IOException {
            var buffer = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(buffer)) {
                out.writeInt(1);
                uuid(out, attempt().run());
                uuid(out, offer.trial().lease());
                out.writeUTF(offer.pin());
                out.writeLong(offer.observed());
            }
            return buffer.toByteArray();
        }

        static UUID origin(byte[] bytes) throws IOException {
            try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
                if (in.readInt() != 1) throw new UnsupportedOperationException("learned artifact version");
                return uuid(in);
            }
        }

        static ArtifactEvent decode(byte[] bytes, Map<UUID,TrialEvent> trials) throws IOException {
            try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
                if (in.readInt() != 1) throw new UnsupportedOperationException("learned artifact version");
                var origin = trials.get(uuid(in));
                if (origin == null || !origin.trial().lease().equals(uuid(in))) {
                    throw new IOException("artifact without learned trial provenance");
                }
                var event = new ArtifactEvent(new LearnedArtifact.Offer(origin.trial(), in.readUTF(), in.readLong()));
                if (in.read() != -1) throw new IOException("trailing learned artifact");
                return event;
            }
        }
    }

    private static final class Book {
        boolean published;
        final Window watched;
        final Set<UUID> held=new LinkedHashSet<>();
        Book(){this(null);}
        Book(Window watched){this.watched=watched;}
        // Only an unindexed source can have a tentative scan. It owns no
        // payloads and disappears with that source on generation change.
        Book scan;
        Map<String,Object> streamVersion;
        final LinkedHashMap<UUID,Head> heads=new LinkedHashMap<>();
        final Set<Receipt> used=new HashSet<>();
        final Set<Receipt> uncertainDrops=new HashSet<>();
        final Map<UUID,DeliveryProgress> deliveries=new HashMap<>();
        final Map<UUID,List<LearningEvent>> learning = new HashMap<>();
        final Map<UUID,List<CallEvent>> calls = new HashMap<>();
        final Map<UUID,List<ModelResultEvent>> modelResults = new HashMap<>();
        final Map<UUID,TrialEvent> learnedTrials = new HashMap<>();
        final Map<UUID,LearnedTrial> learnedProgress = new HashMap<>();
        final Map<UUID,WorkEvent> learnedWork = new HashMap<>();
        final Map<UUID,Map<Long,NativeStepEvent>> learnedOperations = new HashMap<>();
        final Map<UUID,Long> completedTrials = new HashMap<>();
        final Map<cc.contract.Lookup.Key,State> learnedArtifacts = new HashMap<>();
        final Map<UUID,DefectEvent> learnedDefects = new HashMap<>();
        final Map<UUID,ArtifactEvent> learnedOffers = new HashMap<>();
        Map<cc.contract.Lookup.Key,State> learnedView = Map.of();

        // Only open learned claims need a cold result. Never publish the mutable interpreter.
        private final Map<UUID,DeliveryProgress.Recovered> learnedOpen=new HashMap<>();
        private Map<UUID,DeliveryProgress.Recovered> learnedOpenSnapshot=Map.of();
        Map<UUID,DeliveryProgress.Recovered> learnedOpenView(){
            if(learnedOpenSnapshot==null)learnedOpenSnapshot=Map.copyOf(learnedOpen);
            return learnedOpenSnapshot;
        }
        private void refreshLearned(UUID run){
            var result=learnedProgress.get(run).recovered();
            if(!result.equals(learnedOpen.put(run,result)))learnedOpenSnapshot=null;
        }

        private final Map<UUID,Boundary> boundaries = new HashMap<>();
        private final Map<UUID,UUID> priorTransfer = new HashMap<>();
        private Map<UUID,Boundary> boundarySnapshot = Map.of();
        Map<UUID,Boundary> boundaryView() {
            if (boundarySnapshot == null) boundarySnapshot = Map.copyOf(boundaries);
            return boundarySnapshot;
        }
        private void rememberBoundary(Status status) {
            var result = status.delivery().orElse(null);
            if (result == null || result.confirmed() == 0) return;
            UUID run = status.run();
            var state = learnedProgress.get(run);
            if (state == null || !(state.execution() instanceof LearnedWork work)
                || state.pending().isPresent() || state.stopped().isPresent() || state.sharedTrip() || state.singleReturn())
                return;
            // A distinct, fully verified ordinary delivery on the same binding supersedes
            // only the earlier comparison. The earlier terminal and receipts stay protected.
            if (result.remaining() == 0 && result.live().isPresent() && state.delivered()) {
                var prior = priorTransfer.get(result.actor());
                var old = boundaries.get(prior);
                if (old != null && old.old().request().grant().equals(work.request().grant())
                    && old.old().request().scope().equals(work.request().scope())
                    && old.old().pin().equals(work.pin()) && old.old().admission().equals(work.admission())
                    && !prior.equals(run) && !old.old().lease().equals(work.lease())) {
                    boundaries.put(prior, new Boundary(old.old(), old.transfer(), TransferState.FOLLOWED));
                    priorTransfer.remove(result.actor());
                    boundarySnapshot = null;
                }
                return;
            }
            if (!result.learnedRecovery() || result.remaining() == 0 || !state.recovered().equals(result)) return;
            var operations = learnedOperations.get(run);
            if (operations == null || operations.isEmpty()) return;
            // Ordering is verified when each step enters the bounded execution journal.
            var last = operations.get(Collections.max(operations.keySet()));
            if (!(last.step() instanceof LearnedTrialJournal.Report step)) return;
            var change = switch (step.value().evidence()) {
                case LearnedTrial.LearnedTransfer t -> t.report().change();
                case LearnedTrial.Transfer t -> t.report().change();
                default -> Optional.<TransferChange>empty();
            };
            if (change.isEmpty() || !result.receipts().getLast().equals(change.get().ticket().operation())) return;
            priorTransfer.put(result.actor(), run);
            boundaries.put(run, new Boundary(work, change.get(), TransferState.RECHECK));
            boundarySnapshot = null;
        }

        private Map<UUID,DeliveryProgress> deliveryView=Map.of();
        Map<UUID,DeliveryProgress> deliveryView(){
            if(deliveryView==null)deliveryView=Map.copyOf(deliveries);
            return deliveryView;
        }
        boolean reserved(Receipt key){return used.contains(key) || uncertainDrops.contains(key);}
        int format=1;
        final Map<Actor,Registration> members=new HashMap<>();
        final Map<Scope,CommandReply> lists=new HashMap<>();
        // Keep admissions independently of terminal retention. Reuse never advances the index.
        final Map<cc.contract.Lookup.Key,Cells.Result> methods=new HashMap<>();
        final Set<UUID> decisions=new HashSet<>();
        Cells.Index index;
        Cells.Index index(){
            if(index==null)index=new Cells.Index(methods.size(),methods);
            return index;
        }
        boolean allows(Cells.Result result){
            var key=result.key();
            var member=members.get(new Actor(key.scope(),key.actor()));
            if(member==null || !member.scope().equals(key.scope()) || result.expected()!=methods.size())return false;
            var previous=methods.get(key);
            return result.trial()?previous==null && methods.size()<MAX_RUNS && !decisions.contains(result.decision()):
                previous!=null && previous.decision().equals(result.decision()) && previous.program().equals(result.program());
        }
        void observe(Cells.Result result)throws IOException{
            if(!allows(result))throw new IOException("superseded observation");
            if(result.trial()){
                methods.put(result.key(),result);decisions.add(result.decision());index=null;
            }
        }
        Roster roster;
        Roster roster(){
            if(roster==null)roster=new Roster(Map.copyOf(members),Map.copyOf(lists));
            return roster;
        }
        boolean allowed(Registration record){
            var known=members.get(record.actor());
            return known==null?members.size()<MAX_RUNS:known.scope().equals(record.scope());
        }
        void register(Registration record,boolean checkpoint)throws IOException{
            if(!allowed(record))throw new IOException("conflicting registration");
            if(members.putIfAbsent(record.actor(),record)!=null){
                if(checkpoint)throw new IOException("duplicate registration");
                return;
            }
            var list=lists.getOrDefault(record.scope(),EMPTY_LIST);
            var ids=new ArrayList<>(list.villagers());
            if(ids.size()<16)ids.add(record.villager());
            lists.put(record.scope(),new CommandReply(Answer.CITIZENS,ids,list.total()+1));
            roster=null;
        }
        int slot;
        long size;
        byte[] chain=new byte[32];

        static boolean pickupTransition(Head before,Snapshot row,byte armKind){
            var status=row.status();
            var next=PickupCodec.ticket(status);
            if(armKind==PICKUP)return before!=null && before.phase()==Phase.PENDING && before.revision()==1 &&
                before.pickup()==null && next!=null && status.phase()==Phase.PENDING &&
                next.origin().ticket().equals(before.crop()) && before.scope().equals(row.scope()) &&
                before.trace().equals(status.trace()) && before.epoch()==row.epoch() &&
                before.generation()==row.generation();
            if(armKind==DEPOSIT)return before!=null && before.phase()==Phase.PENDING &&
                before.revision()==1 && next!=null && status.phase()==Phase.PENDING &&
                next.equals(before.pickup()) && before.scope().equals(row.scope()) &&
                before.trace().equals(status.trace()) && before.epoch()==row.epoch() &&
                before.generation()==row.generation();
            if(next==null)return before==null || before.pickup()==null;
            return before!=null && status.phase()==Phase.CLOSED && next.equals(before.pickup());
        }
        static boolean depositTransition(Head before,Snapshot row,byte armKind){
            var next=DepositCodec.ticket(row.status());
            var previous=before==null?null:before.deposit();
            if(armKind==DEPOSIT)return previous==null && next!=null && row.status().phase()==Phase.PENDING;
            if(next==null)return previous==null;
            if(row.status().phase()!=Phase.CLOSED)return false;
            return next.equals(previous) || previous==null && row.status().deposit().orElseThrow().outcome()==
                cc.execution.deposit.Contract.TransferOutcome.DENIED;
        }
        static List<Receipt> claims(Snapshot row){
            var transfer=DepositCodec.ticket(row.status());
            if(transfer!=null)return row.status().phase()==Phase.PENDING
                ?List.of(new Receipt(row.scope().world(),row.scope().mode(),transfer.operation())):List.of();
            // The substep reserves the complete origin and its operation in the same commit.
            // Its exact terminal can acknowledge that reservation but cannot claim it again.
            var pickup=PickupCodec.ticket(row.status());
            if(pickup!=null){
                if(row.status().phase()!=Phase.PENDING)return List.of();
                var keys=new ArrayList<Receipt>();
                for(var d:pickup.origin().change().orElseThrow().drops())
                    keys.add(new Receipt(row.scope().world(),row.scope().mode(),d.entity()));
                keys.add(new Receipt(row.scope().world(),row.scope().mode(),pickup.operation()));
                return keys;
            }
            var end=row.status().terminal().orElse(null);
            if(end==null || end.owner().orElse(null)!=Component.Execution)return List.of();
            return end.effects().receipts().stream()
                .map(id->new Receipt(row.scope().world(),row.scope().mode(),id)).toList();
        }
        DeliveryProgress verifyDelivery(byte[] payload)throws IOException{
            var run=DeliveryJournal.run(payload);
            var head=heads.get(run);
            if(head==null || head.revision()!=1 || head.phase()!=Phase.PENDING || head.refused())
                throw new IOException("delivery parent unavailable");
            var previous=deliveries.get(run);
            if(previous==null && (head.pickup()!=null || head.deposit()!=null))
                throw new IOException("delivery declared after an effect intent");
            var next=DeliveryJournal.advance(payload,previous,head.crop(),head.deposit());
            var demand=next.demand();
            if(!demand.run().equals(run) || !demand.scope().equals(head.scope()) ||
                    !demand.trace().equals(head.trace()) || demand.epoch()!=head.epoch() ||
                    demand.generation()!=head.generation())
                throw new IOException("delivery parent changed");
            if(deliveryClaims(next).stream().anyMatch(this::reserved))
                throw new IOException("later operation or origin already reserved");
            return next;
        }
        private static List<Receipt> deliveryClaims(DeliveryProgress progress){
            var scope=progress.demand().scope();
            List<UUID> ids=switch(progress.sequence()){
                case 3 -> List.of(progress.following().orElseThrow().operation());
                case DeliveryJournal.LATER_PICKUP -> {
                    var pickup=progress.later().orElseThrow().pickup();
                    var held=new ArrayList<UUID>();
                    for(var item:pickup.origin().change().orElseThrow().drops())held.add(item.entity());
                    held.add(pickup.operation());
                    yield held;
                }
                case DeliveryJournal.LATER_DEPOSIT ->
                    List.of(progress.later().orElseThrow().deposit().orElseThrow().operation());
                default -> List.of();
            };
            return ids.stream().map(id->new Receipt(scope.world(),scope.mode(),id)).toList();
        }
        private static void pickupReceipts(List<UUID> receipts,cc.execution.pickup.Contract.Ticket pickup,boolean held){
            if(pickup==null)return;
            for(var item:pickup.origin().change().orElseThrow().drops())receipts.add(item.entity());
            if(held)receipts.add(pickup.operation());
        }
        private static void deliveryReceipts(List<UUID> receipts,TransferReport report){
            pickupReceipts(receipts,report.ticket().pickup().ticket(),true);
            receipts.add(report.ticket().operation());
        }
        private static DeliveryProgress.Recovered confirmedRecovery(DeliveryProgress progress){
            var receipts=new ArrayList<UUID>();
            progress.first().ifPresent(r->deliveryReceipts(receipts,r));
            progress.later().flatMap(DeliveryProgress.Later::receipt).ifPresent(r->deliveryReceipts(receipts,r));
            return recoveredResult(progress,receipts);
        }
        private static DeliveryProgress.Recovered recoveredResult(DeliveryProgress progress,List<UUID> receipts){
            var demand=progress.demand();
            return new DeliveryProgress.Recovered(demand.grant().actor(),demand.deadline(),demand.quantity(),
                progress.confirmed(),receipts);
        }
        // Validate the original trial encoding before presenting its delivery-only view.
        private static DeliveryProgress.Recovered historicalRecovery(Head head,DeliveryProgress progress){
            var receipts=new ArrayList<UUID>();
            pickupReceipts(receipts,head.pickup(),head.deposit()!=null);
            progress.first().ifPresent(r->receipts.add(r.ticket().operation()));
            progress.later().ifPresent(leg->{
                pickupReceipts(receipts,leg.pickup(),leg.deposit().isPresent());
                leg.receipt().ifPresent(r->receipts.add(r.ticket().operation()));
            });
            return recoveredResult(progress,receipts);
        }
        static Snapshot recoveryRow(Head head,DeliveryProgress progress){
            return recoveryRow(head,progress,confirmedRecovery(progress));
        }
        private static Snapshot recoveryRow(Head head,DeliveryProgress progress,DeliveryProgress.Recovered result){
            return coldRow(head,progress.demand().run(),result);
        }
        static Snapshot coldRow(Head head,UUID run,DeliveryProgress.Recovered result){
            return new Snapshot(head.scope(),Math.incrementExact(head.epoch()),Math.incrementExact(head.generation()),
                head.revision()+1,Lifecycle.recoveredDelivery(run,head.trace(),result));
        }
        boolean learnedRecoveryMatches(Snapshot row){
            var run=row.status().run();
            var state=learnedProgress.get(run);
            return state!=null && learningOpen(state.execution().request())
                && row.equals(coldRow(heads.get(run),run,state.recovered()));
        }
        boolean recoveryMatches(Snapshot row,boolean historical){
            var run=row.status().run();
            var before=heads.get(run);
            var progress=deliveries.get(run);
            if(before==null || before.phase()!=Phase.PENDING || before.revision()!=1 || progress==null)return false;
            var expected=historical?historicalRecovery(before,progress):confirmedRecovery(progress);
            return row.equals(recoveryRow(before,progress,expected));
        }
        private static long latestObservation(Head head,DeliveryProgress progress){
            var later=progress.later().orElse(null);
            if(later!=null){
                var received=later.receipt().orElse(null);
                if(received!=null)return received.change().orElseThrow().tick();
                var armed=later.deposit().orElse(null);
                if(armed!=null)return armed.pickup().change().orElseThrow().tick();
                return later.pickup().origin().change().orElseThrow().tick();
            }
            var first=progress.first().orElse(null);
            if(first!=null)return first.change().orElseThrow().tick();
            if(head.deposit()!=null)return head.deposit().pickup().change().orElseThrow().tick();
            if(head.pickup()!=null)return head.pickup().origin().change().orElseThrow().tick();
            return -1;
        }
        static Optional<Snapshot> liveRow(Head head,DeliveryProgress progress,long observed,long settled,Reason reason){
            var demand=progress.demand();
            long deadline=demand.deadline();
            if(progress.route().isEmpty() || reason==null || (reason==Reason.NONE)!=(progress.remaining()==0) ||
                observed<deadline-400 || observed>=deadline-120 || observed!=latestObservation(head,progress) ||
                observed-(deadline-400)<progress.route().getLast().ticks() || settled<observed || settled>deadline)
                return Optional.empty();
            var confirmed=confirmedRecovery(progress);
            var result=new DeliveryProgress.Recovered(confirmed.actor(),deadline,confirmed.requested(),confirmed.confirmed(),
                confirmed.receipts(),Optional.of(new DeliveryProgress.LiveBoundary(observed,settled)));
            return Optional.of(new Snapshot(head.scope(),head.epoch(),head.generation(),head.revision()+1,
                Lifecycle.liveDelivery(demand.run(),demand.trace(),progress.route(),result,reason)));
        }
        boolean liveMatches(Snapshot row){
            var status=row.status();
            var before=heads.get(status.run());
            var progress=deliveries.get(status.run());
            var time=status.delivery().flatMap(DeliveryProgress.Recovered::live);
            if(before==null || before.phase()!=Phase.PENDING || before.revision()!=1 || progress==null || time.isEmpty())
                return false;
            var clock=time.get();
            return liveRow(before,progress,clock.observedTick(),clock.settledTick(),
                status.terminal().orElseThrow().reason()).filter(row::equals).isPresent();
        }
        Snapshot deliveryReadback(Snapshot row)throws IOException{
            var status=row.status();
            if(status.delivery().isEmpty() || status.delivery().orElseThrow().live().isPresent())return row;
            if(learnedRecovery(status)){
                var state=learnedProgress.get(status.run());
                if(!published || state==null || !status.delivery().orElseThrow().equals(state.recovered()))
                    throw new IOException("unverified learned recovery");
                return row;
            }
            var progress=deliveries.get(status.run());
            if(!published || progress==null)throw new IOException("unverified recovered delivery");
            var confirmed=confirmedRecovery(progress);
            if(status.delivery().filter(confirmed::equals).isPresent())return row;
            return new Snapshot(row.scope(),row.epoch(),row.generation(),row.revision(),
                Lifecycle.recoveredDelivery(status.run(),status.trace(),confirmed));
        }
        boolean learningOpen(Learning.Attempt attempt) { return learningOpen(attempt.request()); }

        boolean learningOpen(LearnedExecution.Request attempt) {
            var head = heads.get(attempt.run());
            return head != null && !learnedDefects.containsKey(attempt.run()) && !head.refused() && head.revision() == attempt.revision()
                && (head.phase() == Phase.ACTIVE || head.phase() == Phase.PENDING)
                && head.scope().equals(attempt.scope()) && head.trace().equals(attempt.trace())
                && head.epoch() == attempt.epoch() && head.generation() == attempt.generation()
                && head.intent() == null && head.crop() == null && !deliveries.containsKey(attempt.run());
        }

        ExecutionRecord learningReadback(ExecutionRecord event) {
            UUID run = event.request().run();
            if (event instanceof TrialEvent) return learnedTrials.get(run);
            if (event instanceof WorkEvent) return learnedWork.get(run);
            if (event instanceof DefectEvent) return learnedDefects.get(run);
            if (event instanceof ArtifactEvent artifact) return learnedOffers.get(run);
            if (event instanceof NativeStepEvent step) {
                return learnedOperations.getOrDefault(run, Map.of()).get(step.position());
            }
            if (event instanceof NativeRouteEvent) {
                var state = learnedProgress.get(run);
                return state == null ? null : state.singleReturnRoute()
                    .map(route -> new NativeRouteEvent(state.execution(), route)).orElse(null);
            }
            if (event instanceof CallEvent call) {
                var saved = calls.getOrDefault(run, List.of());
                int index = call.call().number() - call.attempt().initial().calls() - 1;
                return index >= 0 && index < saved.size() ? saved.get(index) : null;
            }
            if (event instanceof ModelResultEvent result) {
                int number = result.result().call().number() - result.attempt().initial().calls();
                var saved = modelResults.getOrDefault(run, List.of());
                return number <= saved.size() ? saved.get(number - 1) : null;
            }
            var saved = learning.getOrDefault(run, List.of());
            return event.position() <= saved.size() ? saved.get((int) event.position() - 1) : null;
        }

        private static cc.contract.Lookup.Key key(Learning.Attempt attempt) {
            var g = attempt.grant();
            return new cc.contract.Lookup.Key(attempt.scope(), g.actor(), g.key());
        }

        private Optional<Learning.Repair> repairOrigin(LearnedArtifact original, Defect defect) {
            var results = modelResults.getOrDefault(original.firstTrial(), List.of());
            if (results.size() != 1) return Optional.empty();
            var first = results.getFirst().result();
            if (!first.checked() || first.call().number() != 1 || !first.proof().equals(original.checkedProof())
                || !first.response().equals(original.body().program())) return Optional.empty();
            var prior = new Learning.Rejection(first.call().id(), first.responseDigest(), first.responseBytes());
            return Optional.of(new Learning.Repair(original.firstTrial(), original.checkedProof(),
                defect.work().request().run(), original.pin(), 2, prior, first.call().inputBytes()));
        }

        // Reconstruct authority from earlier verified facts during replay. Current permissions
        // are checked separately on live offers, never retroactively applied to history.
        private boolean boundRepair(Learning.Attempt attempt, boolean dispatched) {
            var state = learnedArtifacts.get(key(attempt));
            if (state == null || !state.quarantined() || attempt.repair().isEmpty()
                || !state.origin().equals(attempt.repair())) return false;
            var prior = state.defect().orElseThrow().work().request();
            var failed = heads.get(prior.run());
            var admission = heads.get(state.original().firstTrial());
            return failed != null && failed.phase() == Phase.CLOSED && admission != null && admission.phase() == Phase.CLOSED
                && prior.grant().equals(attempt.grant()) && prior.quantity() == attempt.quantity()
                && state.consumed().equals(dispatched ? Optional.of(attempt.run()) : Optional.empty())
                && learnedOpen.entrySet().stream().noneMatch(e -> e.getValue().actor().equals(attempt.grant().actor())
                    && !e.getKey().equals(attempt.run()));
        }

        private boolean repairPacket(Learning.Call call) {
            var attempt = call.attempt();
            if (!boundRepair(attempt, false)) return false;
            var old = learnedArtifacts.get(key(attempt)).original();
            var generator = new cc.research.generationrequest.Real();
            var evaluation = generator.check(old.body().program(), attempt.quantity());
            if (!(evaluation instanceof cc.research.generationrequest.Contract.Failure failure)) return false;
            var packet = generator.encode(attempt.quantity(), Optional.of(failure), call.format());
            return packet.length == call.inputBytes() && Learning.digest(packet).equals(call.inputDigest());
        }

        boolean allowsCall(CallEvent event) {
            var call = event.call();
            UUID run = call.attempt().run();
            var windows = learning.getOrDefault(run, List.of());
            var previous = calls.getOrDefault(run, List.of());
            if (!learningOpen(event.attempt()) || windows.isEmpty() || !call.window().equals(windows.getLast().active())
                || call.number() != previous.size() + event.attempt().initial().calls() + 1) return false;
            if (event.attempt().repair().isPresent()) return previous.isEmpty() && repairPacket(call);
            if (call.number() == 1) return true;
            var results = modelResults.getOrDefault(run, List.of());
            if (results.size() != 1) return false;
            var original = results.getFirst().result();
            return !original.checked() && original.call().format() == call.format() && call.rejected().filter(evidence ->
                evidence.firstCall().equals(original.call().id()) && evidence.digest().equals(original.responseDigest())
                && evidence.bytes() == original.responseBytes()).isPresent();
        }

        boolean allowsModelResult(ModelResultEvent event) {
            var result = event.result();
            UUID run = event.attempt().run();
            var intents = calls.getOrDefault(run, List.of());
            var saved = modelResults.getOrDefault(run, List.of());
            var initial = event.attempt().initial();
            if (!learningOpen(event.attempt()) || intents.isEmpty() || intents.size() + initial.calls() != result.call().number()
                || !intents.getLast().call().equals(result.call()) || saved.size() + 1 + initial.calls() != result.call().number()) {
                return false;
            }
            boolean checked = new cc.research.generationrequest.Real().check(result.response(),
                event.attempt().quantity(), result.call().format()) instanceof cc.research.generationrequest.Contract.Candidate;
            if (checked != result.checked()) return false;
            var prior = saved.isEmpty() ? null : saved.getLast().result();
            return (prior == null || !prior.proof().equals(result.proof()) && result.observed() >= prior.observed())
                && result.charges().inputBytes() == result.call().inputBytes() + (prior == null ? initial.inputBytes() : prior.charges().inputBytes())
                && result.charges().outputBytes() == result.responseBytes() + (prior == null ? initial.outputBytes() : prior.charges().outputBytes());
        }

        private boolean allowsTrial(TrialEvent record) {
            var attempt = record.attempt();
            var trial = record.trial();
            if (!learningOpen(attempt) || learnedProgress.containsKey(attempt.run())
                || attempt.repair().isPresent() && !boundRepair(attempt, true)) return false;
            var windows = learning.getOrDefault(attempt.run(), List.of());
            var results = modelResults.getOrDefault(attempt.run(), List.of());
            if (windows.isEmpty() || results.isEmpty() || !trial.activation().equals(windows.getLast().active())
                || !trial.binds(results.getLast().result())
                || results.getLast().result().call().format() == Format.SHARED_TRIP && attempt.quantity() != 2) {
                return false;
            }
            return claimFree(trial);
        }

        private boolean claimFree(LearnedExecution execution) {
            var actor = execution.request().grant().actor();
            return learnedProgress.values().stream().map(LearnedTrial::execution).noneMatch(other ->
                other.lease().equals(execution.lease())
                || other.request().grant().actor().equals(actor) && learningOpen(other.request()));
        }

        private Optional<cc.research.generationrequest.Contract.Candidate> checkedWork(WorkEvent event) {
            var work = event.work();
            UUID run = work.request().run();
            var state = learnedArtifacts.get(work.key());
            if (state == null || state.quarantined() || work.catalogRevision() != state.revision()
                || !work.binds(state.current()) || !claimFree(work)
                || !learningOpen(work.request()) || learnedProgress.containsKey(run) || learning.containsKey(run)) {
                return Optional.empty();
            }
            var artifact = state.current();
            var evaluated = new cc.research.generationrequest.Real().check(artifact.body().program(), work.request().quantity());
            return evaluated instanceof cc.research.generationrequest.Contract.Candidate candidate && artifact.supports(candidate)
                ? Optional.of(candidate) : Optional.empty();
        }

        private boolean allowsDefect(DefectEvent event) {
            var work = event.defect().work();
            var state = learnedArtifacts.get(work.key());
            var run = event.request().run();
            if (state == null || state.defect().isPresent() || work.catalogRevision() != state.revision()
                || !event.defect().binds(state.original()) || !claimFree(work)
                || !learningOpen(event.request()) || learnedProgress.containsKey(run) || learning.containsKey(run)) {
                return false;
            }
            var proof = new cc.research.admissiondecision.Real().shortfall(state.original(), event.request().quantity());
            return proof.isPresent() && proof.getAsInt() == event.defect().ceiling();
        }

        private boolean allowsNativeStep(NativeStepEvent event) {
            var attempt = event.request();
            var run = attempt.run();
            var state = learnedProgress.get(run);
            if (!learningOpen(attempt) || state == null || !state.execution().equals(event.execution())
                || learnedOperations.getOrDefault(run, Map.of()).containsKey(event.position())
                || event.reservations().stream().anyMatch(this::reserved)) {
                return false;
            }
            return switch (event.step()) {
                case LearnedTrialJournal.BindPair pair -> state.permits(pair.value());
                case LearnedTrialJournal.Arm arm -> state.permits(arm.value());
                case LearnedTrialJournal.Report report -> state.permits(report.value());
                case LearnedTrialJournal.Condition condition -> state.permits(condition.value());
            };
        }

        private boolean allowsNativeRoute(NativeRouteEvent event) {
            var state = learnedProgress.get(event.request().run());
            return learningOpen(event.request()) && state != null && state.execution().equals(event.execution())
                && state.permits(event.route());
        }

        private NativeStepEvent decodeNative(byte[] frame) throws IOException {
            var run = LearnedTrialJournal.run(frame);
            var state = learnedProgress.get(run);
            if (state == null) throw new IOException("learned operation before delivery claim");
            return new NativeStepEvent(state.execution(), LearnedTrialJournal.decode(frame, state));
        }

        Map<cc.contract.Lookup.Key,State> learnedMethods() {
            if (learnedView == null) learnedView = Map.copyOf(learnedArtifacts);
            return learnedView;
        }

        private Optional<LearnedArtifact> checkedArtifact(ArtifactEvent event) {
            var offer = event.offer();
            var attempt = event.attempt();
            var origin = learnedTrials.get(attempt.run());
            var progress = learnedProgress.get(attempt.run());
            var settled = completedTrials.get(attempt.run());
            if (origin == null || !origin.trial().equals(offer.trial()) || progress == null || !progress.delivered()
                || settled == null || settled > offer.observed()
                || (attempt.repair().isEmpty() ? learnedArtifacts.containsKey(offer.key()) : !boundRepair(attempt, true))) {
                return Optional.empty();
            }
            var stored = modelResults.get(attempt.run()).getLast().result();
            if (!offer.trial().binds(stored) || stored.call().format() != Format.SEQUENTIAL) return Optional.empty();
            var checked = new cc.research.generationrequest.Real().check(stored.response(), attempt.quantity());
            if (!(checked instanceof cc.research.generationrequest.Contract.Candidate candidate)) return Optional.empty();
            var artifact = LearnedArtifact.from(offer.trial(), candidate);
            if (attempt.repair().isPresent()) {
                var link = attempt.repair().get();
                if (artifact.pin().equals(link.pin()) || artifact.checkedProof().equals(link.proof())) return Optional.empty();
            }
            return artifact.pin().equals(offer.pin()) ? Optional.of(artifact) : Optional.empty();
        }

        boolean allowsLearning(ExecutionRecord record) {
            if (record instanceof WorkEvent work) return checkedWork(work).isPresent();
            if (record instanceof DefectEvent defect) return allowsDefect(defect);
            if (record instanceof CallEvent call) return allowsCall(call);
            if (record instanceof ModelResultEvent result) return allowsModelResult(result);
            if (record instanceof TrialEvent trial) return allowsTrial(trial);
            if (record instanceof NativeStepEvent step) return allowsNativeStep(step);
            if (record instanceof NativeRouteEvent route) return allowsNativeRoute(route);
            if (record instanceof ArtifactEvent artifact) return checkedArtifact(artifact).isPresent();
            var event = (LearningEvent) record;
            var attempt = event.attempt();
            if (!learningOpen(attempt)) return false;
            var events = learning.getOrDefault(attempt.run(), List.of());
            if (event.position() != events.size() + 1L) return false;
            if (attempt.repair().isPresent() && !boundRepair(attempt, event.prepared().stage() == Learning.Stage.DELIVER))
                return false;
            var previous = events.isEmpty() ? null : events.getLast();
            if (event.active() != null) {
                return previous != null && previous.active() == null && event.prepared().equals(previous.prepared());
            }
            if (!event.prepared().follows(previous == null ? null : previous.active())
                || events.stream().anyMatch(saved -> saved.prepared().proof().equals(event.prepared().proof()))) return false;
            if (event.prepared().stage() != Learning.Stage.DELIVER) return true;
            var results = modelResults.getOrDefault(attempt.run(), List.of());
            if (results.isEmpty()) return false;
            var candidate = results.getLast().result();
            return candidate.checked() && event.prepared().proof().equals(candidate.proof())
                && event.prepared().charges().equals(candidate.charges()) && event.prepared().observed() >= candidate.observed();
        }

        boolean nativeLearningMatches(Snapshot row) {
            var state = learnedProgress.get(row.status().run());
            var status = row.status();
            if (state == null) return false;
            var execution = state.execution();
            boolean ordinary = execution instanceof LearnedWork;
            if (ordinary ? !nativeWorkResult(status) : !nativeLearningResult(status)) return false;
            var attempt = execution.request();
            if (!learningOpen(attempt) || !row.scope().equals(attempt.scope()) || row.epoch() != attempt.epoch()
                || row.generation() != attempt.generation() || row.revision() != 2 || !status.trace().equals(attempt.trace())) {
                return false;
            }
            var route = status.stages();
            var owners = List.of(Component.Domain, Component.Knowledge, Component.Resolver,
                ordinary ? Component.Coordination : Component.Research, Component.Execution);
            var prior = status.trace();
            var outputs = new HashSet<UUID>();
            outputs.add(prior);
            long last = -1;
            for (int n = 0; n < owners.size(); n++) {
                var stage = route.get(n);
                String code = n < 3 ? "command" : n == 3
                    ? (ordinary ? "LEARNED_WORK_ASSIGNED" : "LEARNED_CANDIDATE")
                    : (ordinary ? "LEARNED_WORK" : "LEARNED_TRIAL");
                if (stage.owner() != owners.get(n) || stage.binding() != Binding.REAL || stage.sequence() != n + 1
                    || !code.equals(stage.code()) || !stage.predecessor().equals(prior) || !outputs.add(stage.output())
                    || stage.evidence() == null || stage.version() != 2 || stage.previewOnly() || stage.ticks() < last) {
                    return false;
                }
                last = stage.ticks();
                prior = stage.output();
            }
            if (!route.get(3).evidence().equals(execution.proof())
                || ordinary && !route.get(2).output().equals(execution.proof())
                || !route.getLast().evidence().equals(execution.lease())) return false;
            var saved = status.delivery().orElseThrow();
            long settled = saved.live().orElseThrow().settledTick();
            var reason = status.terminal().orElseThrow().reason();
            long arrival = execution instanceof Learning.Trial trial ? trial.attempt().limits().arrival()
                : execution.executionWindow().entry();
            if (last != settled - arrival) return false;
            try {
                var expected = state.projection(settled, reason);
                return saved.equals(expected) && status.equals(Lifecycle.liveDelivery(attempt.run(), attempt.trace(),
                    route, expected, reason));
            } catch (IllegalArgumentException invalid) {
                return false;
            }
        }

        boolean learningMatches(Snapshot row) {
            var status = row.status();
            var windows = learning.getOrDefault(status.run(), List.of());
            if (windows.isEmpty() || !learningResult(status)
                || !learnedOperations.getOrDefault(status.run(), Map.of()).isEmpty()) return false;
            var attempt = windows.getFirst().attempt();
            if (!learningOpen(attempt) || !row.scope().equals(attempt.scope()) || row.epoch() != attempt.epoch()
                || row.generation() != attempt.generation() || row.revision() != 2 || !status.trace().equals(attempt.trace())) {
                return false;
            }
            var research = status.stages().getLast();
            var limits = attempt.limits();
            if (research.ticks() < 0 || research.ticks() > limits.hardDeadline() - limits.arrival()) return false;
            long settled = limits.arrival() + research.ticks();
            long deadline = settled + status.remaining();
            if (deadline != limits.hardDeadline() && deadline != limits.arrival() + Learning.ORDINARY_TICKS) return false;
            var results = modelResults.getOrDefault(status.run(), List.of());
            if ("CANDIDATE_CHECKED".equals(research.code())) {
                if (results.isEmpty()) return false;
                var checked = results.getLast().result();
                return checked.checked() && checked.proof().equals(research.evidence())
                    && checked.observed() <= settled && settled <= checked.call().window().cutoff();
            }
            return windows.stream().anyMatch(window -> window.prepared().proof().equals(research.evidence())
                    && window.prepared().observed() <= settled)
                || calls.getOrDefault(status.run(), List.of()).stream().anyMatch(call ->
                    call.call().id().equals(research.evidence()) && call.call().observed() <= settled)
                || results.stream().anyMatch(result -> result.result().proof().equals(research.evidence())
                    && result.result().observed() <= settled);
        }

        void fold(Change event)throws Exception{
            if (event.kind() == LEARNED_ARTIFACT) {
                var offer = ArtifactEvent.decode(event.payload(), learnedTrials);
                var artifact = checkedArtifact(offer).orElseThrow(() -> new IOException("unverified learned artifact"));
                var previous = learnedArtifacts.get(artifact.key());
                var next = previous == null ? new State(artifact, Optional.empty())
                    : new State(previous.original(), previous.defect(), previous.origin(), previous.consumed(), Optional.of(artifact));
                learnedArtifacts.put(artifact.key(), next);
                learnedOffers.put(artifact.firstTrial(), offer);
                learnedView = null;
                var digest = MessageDigest.getInstance("SHA-256");
                advance(event, digest, digest.digest(event.payload()));
                return;
            }
            if (event.kind() == LEARNED_DEFECT) {
                var decision = DefectEvent.decode(event.payload());
                if (!allowsDefect(decision)) throw new IOException("unverified learned shortfall");
                var key = decision.defect().work().key();
                var original = learnedArtifacts.get(key).original();
                learnedArtifacts.put(key, new State(original, Optional.of(decision.defect()),
                    repairOrigin(original, decision.defect()), Optional.empty(), Optional.empty()));
                learnedDefects.put(decision.request().run(), decision);
                learnedView = null;
                var digest = MessageDigest.getInstance("SHA-256");
                advance(event, digest, digest.digest(event.payload()));
                return;
            }
            if (event.kind() == LEARNED_WORK) {
                var opening = WorkEvent.decode(event.payload());
                var program = checkedWork(opening).orElseThrow(() -> new IOException("unverified ordinary learned claim"));
                UUID run = opening.request().run();
                learnedWork.put(run, opening);
                learnedProgress.put(run, new LearnedTrial(opening.work(), program));
                refreshLearned(run);
                var digest = MessageDigest.getInstance("SHA-256");
                advance(event, digest, digest.digest(event.payload()));
                return;
            }
            if (event.kind() == LEARNED_ROUTE) {
                var run = LearnedTrialJournal.singleReturnRun(event.payload());
                var state = learnedProgress.get(run);
                if (state == null) throw new IOException("ordered route before confirmed trial");
                var route = LearnedTrialJournal.decodeSingleReturn(event.payload(), state.execution());
                var declaration = new NativeRouteEvent(state.execution(), route);
                if (!allowsNativeRoute(declaration)) throw new IOException("unverified ordered route");
                state.bind(route);
                var digest = MessageDigest.getInstance("SHA-256");
                advance(event, digest, digest.digest(event.payload()));
                return;
            }
            if (event.kind() == LEARNED_OPERATION) {
                var nativeStep = decodeNative(event.payload());
                if (!allowsNativeStep(nativeStep)) throw new IOException("unverified learned operation");
                var run = nativeStep.request().run();
                var state = learnedProgress.get(run);
                switch (nativeStep.step()) {
                    case LearnedTrialJournal.BindPair pair -> state.bind(pair.value());
                    case LearnedTrialJournal.Arm arm -> state.arm(arm.value());
                    case LearnedTrialJournal.Report report -> state.accept(report.value());
                    case LearnedTrialJournal.Condition condition -> state.observe(condition.value());
                }
                if (nativeStep.step() instanceof LearnedTrialJournal.Report report
                    && (report.value().evidence() instanceof LearnedTrial.Transfer
                        || report.value().evidence() instanceof LearnedTrial.LearnedTransfer
                        || report.value().evidence() instanceof LearnedTrial.BatchTransfer)) refreshLearned(run);
                used.addAll(nativeStep.reservations());
                learnedOperations.computeIfAbsent(run, ignored -> new HashMap<>()).put(nativeStep.position(), nativeStep);
                var digest = MessageDigest.getInstance("SHA-256");
                advance(event, digest, digest.digest(event.payload()));
                return;
            }
            if (event.kind() == LEARNED_TRIAL) {
                var opened = TrialEvent.decode(event.payload());
                if (!allowsTrial(opened)) throw new IOException("unverified learned trial");
                learnedTrials.put(opened.attempt().run(), opened);
                var run = opened.attempt().run();
                var checked = modelResults.get(run).getLast().result();
                var evaluation = new cc.research.generationrequest.Real().check(checked.response(),
                    opened.attempt().quantity(), checked.call().format());
                if (!(evaluation instanceof cc.research.generationrequest.Contract.Candidate program)) {
                    throw new IOException("unverified learned program");
                }
                learnedProgress.put(run, new LearnedTrial(opened.trial(), program));
                refreshLearned(run);
                var digest = MessageDigest.getInstance("SHA-256");
                advance(event, digest, digest.digest(event.payload()));
                return;
            }
            if (event.kind() == MODEL_RESULT) {
                var checked = ModelResultEvent.decode(event.payload());
                if (!allowsModelResult(checked)) throw new IOException("unverified model result");
                modelResults.computeIfAbsent(checked.attempt().run(), run -> new ArrayList<>()).add(checked);
                var digest = MessageDigest.getInstance("SHA-256");
                advance(event, digest, digest.digest(event.payload()));
                return;
            }
            if (event.kind() == MODEL_INTENT) {
                var offered = CallEvent.decode(event.payload());
                if (!allowsCall(offered)) throw new IOException("unverified model intent");
                calls.computeIfAbsent(offered.attempt().run(), run -> new ArrayList<>()).add(offered);
                if (offered.attempt().repair().isPresent()) {
                    var key = key(offered.attempt());
                    var old = learnedArtifacts.get(key);
                    learnedArtifacts.put(key, new State(old.original(), old.defect(), old.origin(),
                        Optional.of(offered.attempt().run()), Optional.empty()));
                    learnedView = null;
                }
                var digest = MessageDigest.getInstance("SHA-256");
                advance(event, digest, digest.digest(event.payload()));
                return;
            }
            if (event.kind() == LEARNING_PROGRESS) {
                var learned = LearningEvent.decode(event.payload());
                if (!allowsLearning(learned)) throw new IOException("unverified learning transition");
                learning.computeIfAbsent(learned.attempt().run(), run -> new ArrayList<>()).add(learned);
                var digest = MessageDigest.getInstance("SHA-256");
                advance(event, digest, digest.digest(event.payload()));
                return;
            }
            if(event.kind()==DELIVERY_PROGRESS){
                var progress=verifyDelivery(event.payload());
                used.addAll(deliveryClaims(progress));
                deliveries.put(progress.demand().run(),progress);
                deliveryView=null;
                var digest=MessageDigest.getInstance("SHA-256");
                advance(event,digest,digest.digest(event.payload()));
                return;
            }
            if(event.kind()==METHOD){
                // A compacted trial retains its checked body, witness and decision, never a loose file.
                var result=event.row().status().reply().flatMap(CommandReply::observation).orElseThrow();
                if(!result.trial() || heads.containsKey(result.run()))throw new IOException("method checkpoint");
                format=3;
                observe(result);
                var digest=MessageDigest.getInstance("SHA-256");
                advance(event,digest,digest.digest(event.payload()));
                return;
            }
            if(event.kind()==MEMBER){
                format=Math.max(format,2);
                register(Registration.read(event.payload()),true);
                var digest=MessageDigest.getInstance("SHA-256");
                advance(event,digest,digest.digest(event.payload()));
                return;
            }
            var row=event.row();
            var status=row.status();
            var before=heads.get(status.run());
            if(event.kind()==LEARNED_RECOVERY){
                if(!learnedRecoveryMatches(row))throw new IOException("unbound learned recovery");
                projectHead(event);
                return;
            }
            if(event.kind()==DELIVERY_RECOVERY || event.kind()==RECOVERY_WITH_CUSTODY ||
                    event.kind()==DELIVERY_LIVE_SETTLEMENT){
                boolean matches=event.kind()==DELIVERY_LIVE_SETTLEMENT?liveMatches(row):
                    recoveryMatches(row,event.kind()==RECOVERY_WITH_CUSTODY);
                if(!matches)throw new IOException("unbound delivery settlement");
                projectHead(event);
                return;
            }
            if (event.kind() == LEARNED_DELIVERY || event.kind() == LEARNED_WORK_DELIVERY) {
                boolean ordinary = event.kind() == LEARNED_WORK_DELIVERY;
                if ((ordinary != nativeWorkResult(status)) || !nativeLearningMatches(row)) {
                    throw new IOException("unbound learned delivery settlement");
                }
                projectHead(event);
                var delivered = status.delivery().orElseThrow();
                if (!ordinary && delivered.remaining() == 0) {
                    completedTrials.put(status.run(), delivered.live().orElseThrow().settledTick());
                }
                return;
            }
            if (event.kind() == LEARNING_SETTLEMENT) {
                if (!learningMatches(row)) throw new IOException("unbound learning settlement");
                projectHead(event);
                return;
            }
            if (learningResult(status)) throw new IOException("learning result without verified lineage");
            if(status.delivery().isPresent())throw new IOException("recovered delivery without verified lineage");
            if(deliveries.containsKey(status.run()) && (event.kind()==SETTLE || event.kind()==REFUSE))
                throw new IOException("bounded delivery requires its own settlement");
            if(!pickupTransition(before,row,event.kind()) || !depositTransition(before,row,event.kind()) ||
                event.kind()==LEGACY && status.harvest().filter(h->h.ticket().collecting()).isPresent())
                throw new IOException("pickup lineage");
            boolean legal=switch(event.kind()){
                case PICKUP,DEPOSIT -> true;
                case LEGACY -> before==null && row.revision()>0;
                case PREPARE -> before==null && row.revision()==0 && Lifecycle.refused(status);
                case ACCEPT -> before!=null && before.revision()==0 && before.refused()
                    && row.revision()==1 && before.trace().equals(status.trace())
                    && before.scope().equals(row.scope()) && before.epoch()==row.epoch()
                    && before.generation()==row.generation() && status.stages().isEmpty()
                    && status.remaining()==400 && (status.phase()==Phase.ACTIVE || status.phase()==Phase.PENDING);
                case START -> before==null && row.revision()==1 && status.phase()==Phase.ACTIVE;
                case ARM -> before==null && row.revision()==1 && status.phase()==Phase.PENDING;
                case REFUSE,SETTLE -> before!=null && before.phase()!=Phase.CLOSED
                    && before.revision()+1==row.revision() && before.trace().equals(status.trace())
                    && before.scope().equals(row.scope()) && before.epoch()<=row.epoch()
                    && before.generation()<=row.generation()
                    && (event.kind()==REFUSE ? before.revision()==1 && status.phase()==Phase.RECONCILING
                        : status.phase()==Phase.CLOSED && (!before.refused() || Lifecycle.refused(status)));
                default -> false;
            };
            if(event.kind()==SETTLE && !Objects.equals(before==null?null:before.intent(),MotionCodec.ticket(status)) ||
                status.motion().isPresent() && event.kind()!=SETTLE && event.kind()!=ACCEPT && event.kind()!=LEGACY)
                throw new IOException("unbound movement");
            if(event.kind()==SETTLE && !Objects.equals(before==null?null:before.crop(),HarvestCodec.ticket(status)) ||
                status.harvest().isPresent() && event.kind()!=SETTLE && event.kind()!=ACCEPT &&
                event.kind()!=PICKUP && event.kind()!=DEPOSIT && event.kind()!=LEGACY)
                throw new IOException("unbound harvest");
            if(!legal || before==null && heads.size()>=MAX_RUNS)throw new IOException("invalid transition");
            if(commandResult(status)){
                if(event.kind()!=SETTLE || before.phase()!=Phase.ACTIVE && before.intent()==null && before.crop()==null)throw new IOException("command without opening");
                format=Math.max(format,2);
                var record=Registration.enrollment(row);
                if(record!=null)register(record,false);
                var cell=status.reply().flatMap(CommandReply::observation);
                if(cell.isPresent()){format=3;observe(cell.get());}
            }
            for(var key:claims(row))
                if(uncertainDrops.contains(key) || !used.add(key))throw new IOException("duplicate execution receipt");
            // The same native identity may be observed again after an interrupted effect.
            // Reserve it against future claims without treating the observation as a second credit.
            status.harvest().filter(h->h.outcome()==cc.execution.harvest.Contract.Outcome.UNCERTAIN)
                .flatMap(cc.execution.harvest.Contract.Report::change).ifPresent(c->c.drops().forEach(d->
                    uncertainDrops.add(new Receipt(row.scope().world(),row.scope().mode(),d.entity()))));
            projectHead(event);
        }
        private void projectHead(Change event)throws Exception{
            var row=event.row();
            var status=row.status();
            var digest=MessageDigest.getInstance("SHA-256");
            var fingerprint=digest.digest(event.payload());
            // Apply the same reservation rule to the opening and every
            // successor. A clean terminal releases it. An uncertain one does not.
            if (status.phase() == Phase.CLOSED && learnedOpen.remove(status.run()) != null) {
                learnedOpenSnapshot = null;
                rememberBoundary(status);
            }
            Status answer=null;
            if(watched!=null && watched.includes(row.scope())){
                if(Lifecycle.reserved(status))held.add(status.run());
                else held.remove(status.run());
                if(status.phase()==Phase.CLOSED && !Lifecycle.refused(status)
                        && watched.ids().contains(status.run()))
                    answer=status.delivery().filter(result->result.live().isEmpty() && !result.learnedRecovery()).isPresent()?
                        Lifecycle.recoveredDelivery(status.run(),status.trace(),confirmedRecovery(deliveries.get(status.run()))):
                        status;
            }
            // Only a verified, fully settled teaching trial can have a publication decision.
            cc.contract.Lookup.Key teaching=null;
            if((event.kind()==LEARNED_DELIVERY || event.kind()==LEARNED_RECOVERY)
                    && status.delivery().orElseThrow().remaining()==0){
                var origin=learnedTrials.get(status.run());
                if(origin!=null){
                    var attempt=origin.attempt();
                    teaching=new cc.contract.Lookup.Key(attempt.scope(),attempt.grant().actor(),attempt.grant().key());
                }
            }
            heads.putLast(status.run(),new Head(row.revision(),row.scope(),status.trace(),row.epoch(),
                row.generation(),status.phase(),Lifecycle.refused(status),fingerprint,answer,MotionCodec.ticket(status),
                HarvestCodec.ticket(status),PickupCodec.ticket(status),DepositCodec.ticket(status),teaching));
            advance(event,digest,fingerprint);
        }
        void advance(Change event,MessageDigest digest,byte[] fingerprint)throws IOException{
            digest.update(chain);
            digest.update(event.kind());
            chain=digest.digest(fingerprint);
            size+=5L+event.payload().length;
            if(size>LOG_LIMIT)throw new IOException("event capacity");
        }
        static boolean matches(Head head,byte[] payload)throws Exception{
            return Arrays.equals(head.fingerprint(),MessageDigest.getInstance("SHA-256").digest(payload));
        }
        void verify(Snapshot row,byte[] payload)throws Exception{
            var head=heads.get(row.status().run());
            if(published && head==null)throw new IOException("run outside committed inventory");
            if(head!=null && !matches(head,payload))
                throw new IOException("snapshot differs from the committed event");
        }
    }
    private Book book;
    // Keep the committed prefix until both verification and projection succeed.
    // Never fall back to import or an empty world while that proof is outstanding.
    private record RequiredHead(byte[] marker,int slot,long end,byte[] digest){}
    private RequiredHead requiredHead;
    private record RejectedStream(Map<String,Object> stamp,byte[] marker,boolean unsupported){}
    private RejectedStream invalidStream;
    private Path events(int slot){return root.resolve("events."+slot);}
    private Path run(UUID id){return root.resolve(id+".run");}
    private Snapshot checked(Path file)throws Exception{
        return checked(file,false);
    }
    private Snapshot checked(Path file,boolean recovery)throws Exception{
        byte[] data=sealed(file);
        var row=decode(file,data);
        if((commandResult(row.status()) || row.status().motion().isPresent() || row.status().harvest().isPresent() ||
                row.status().delivery().isPresent()) && !book.published)throw new IOException("unpublished command");
        book.verify(row,data);
        if(recovery && book.scan!=null){
            try{book.scan.fold(new Change(LEGACY,data,row));}
            catch(Exception invalid){book.scan=null;} // Full validation remains mandatory on save.
        }
        return book.deliveryReadback(row);
    }
    private static void append(DataOutputStream out,Change event)throws IOException{
        append(out,event.kind(),event.payload());
    }
    private static void append(DataOutputStream out,byte kind,byte[] payload)throws IOException{
        out.writeByte(kind);
        out.writeInt(payload.length);
        out.write(payload);
    }
    private static Change next(DataInputStream in)throws Exception{
        byte kind=in.readByte();
        int size=in.readInt();
        if(size<1 || size>MAX_BYTES-32)throw new IllegalArgumentException("event length");
        byte[] data=new byte[size];
        in.readFully(data);
        // Decoding only sees bytes already read. A transport error above must
        // remain retryable even when file metadata has not changed.
        if(kind==MEMBER || progress(kind))return new Change(kind,data,null);
        try{return new Change(kind,data,decode(null,data));}
        catch(IOException invalid){throw new IllegalArgumentException("event data",invalid);}
    }
    // The atomic head names a committed byte prefix. A pending offset authorizes
    // redoing just its unfinished projection, never repairing an arbitrary old file.
    private void checkpoint(long pending,Collection<UUID> expired)throws Exception{
        writeHead(root.resolve("published"),book,pending,expired);
        book.published=true;
        if(published==null || !expired.isEmpty())publishView();
    }
    private void writeHead(Path file,Book state,long pending,Collection<UUID> expired)throws Exception{
        replace(file,headBytes(state,pending,expired));
    }
    private static byte[] headBytes(Book state,long pending,Collection<UUID> expired)throws IOException{
        var bytes=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(bytes)){
            out.writeInt(state.format);out.writeInt(state.slot);out.writeLong(state.size);out.write(state.chain);
            out.writeLong(pending);
            for(var key:expired)uuid(out,key);
        }
        return bytes.toByteArray();
    }
    private void project(List<Change> changes,Collection<UUID> expired)throws Exception{
        for(var key:expired)Files.deleteIfExists(run(key));
        // Let the filesystem schedule consecutive writes together. Keep every
        // data barrier and install in order under the existing pending marker.
        try(var batch=new Staging()){
            for(var event:changes)if(event.kind()!=LEGACY && !progress(event.kind())){
                stage(batch,run(event.row().status().run()),event.payload());
                if(batch.files.size()==64)install(batch);
            }
            install(batch);
        }
        save(book.heads.keySet());
        // All projected files and the inventory were individually forced.
        // Persist their renames together while the committed marker still
        // names this pending batch. Only then clear its recovery obligation.
        syncDirectory();
        checkpoint(-1,List.of());
    }
    private DataInputStream stream(int slot)throws IOException{
        return new DataInputStream(new BufferedInputStream(Files.newInputStream(events(slot),READ,LinkOption.NOFOLLOW_LINKS)));
    }
    private void load(boolean recovery)throws Exception{
        if(book!=null)return;
        var state=new Book(watched);
        var head=root.resolve("published");
        boolean absent=Files.notExists(head,LinkOption.NOFOLLOW_LINKS);
        if(absent && requiredHead!=null)throw new IOException("missing publication");
        boolean importing=absent && Files.exists(events(0),LinkOption.NOFOLLOW_LINKS);
        if(absent && !Files.notExists(events(1),LinkOption.NOFOLLOW_LINKS))throw new IOException("missing event head");
        if(importing)head=root.resolve("importing");
        else if(absent){
            if(!Files.notExists(events(0),LinkOption.NOFOLLOW_LINKS))throw new IOException("unknown event state");
            for(var id:legacyIndex()){
                byte[] bytes=sealed(run(id));
                state.fold(new Change(LEGACY,bytes,decode(run(id),bytes)));
            }
            book=state;
            return;
        }
        var pending=new ArrayList<Change>();
        var expired=new ArrayList<UUID>();
        byte[] publication=sealed(head);
        try(var in=new DataInputStream(new ByteArrayInputStream(publication))){
            int format=in.readInt();
            if(format<1 || format>3)throw new IOException("unknown event format");
            state.slot=in.readInt();
            long end=in.readLong();
            byte[] digest=in.readNBytes(32);
            long from=in.readLong();
            while(in.available()>0)expired.add(uuid(in));
            if(state.slot<0 || state.slot>1 || end<0 || end>LOG_LIMIT || from< -1 ||
                    from>end || expired.size()>EXPIRY)throw new IOException("event head");
            if(importing && (state.slot!=0 || from!=-1 || !expired.isEmpty() || end==0 || Files.size(events(0))!=end))
                throw new IOException("invalid opening head");
            var prior=requiredHead;
            boolean extended=prior!=null && end>prior.end();
            if(prior!=null && !Arrays.equals(publication,prior.marker())){
                // Another writer can finish the projection and append to the same
                // stream. A later save cannot re-project the original prefix.
                boolean completed=end==prior.end() && from==-1 && Arrays.equals(digest,prior.digest());
                boolean appended=extended && (from==-1 || from>=prior.end());
                if(state.slot!=prior.slot() || !expired.isEmpty() || !(completed || appended))
                    throw new IOException("different publication during recovery");
            }
            if(recovery && !importing && end>0 && !extended)
                requiredHead=new RequiredHead(publication,state.slot,end,digest);
            var stamp=requiredHead==null?null:streamVersion(state.slot);
            if(stamp!=null && invalidStream!=null && stamp.equals(invalidStream.stamp())
                    && Arrays.equals(publication,invalidStream.marker())){
                if(invalidStream.unsupported())throw new UnsupportedOperationException();
                throw new IOException("unverified committed stream");
            }
            if(stamp!=null && (long)stamp.get("size")<end)throw new IOException("short committed stream");
            if(end!=0)try(var log=stream(state.slot)){
                while(state.size<end){
                    boolean redo=from>=0 && state.size>=from;
                    Change change=next(log);
                    if(importing && change.kind()!=LEGACY)throw new IOException("not an opening inventory");
                    try{state.fold(change);}
                    catch(IOException invalid){throw new IllegalArgumentException("event order",invalid);}
                    if(extended && state.size>=prior.end()){
                        // Verify the exact original event boundary before trusting the suffix.
                        if(state.size!=prior.end() || !Arrays.equals(state.chain,prior.digest()))
                            throw new IllegalArgumentException("different committed prefix");
                        extended=false;
                    }
                    if(redo){
                        if(change.kind()==MEMBER || change.kind()==METHOD || pending.size()>=128)throw new IOException("unexpected batch");
                        pending.add(change);
                    }
                }
            }catch(EOFException|IllegalArgumentException|UnsupportedOperationException invalid){
                if(stamp!=null)invalidStream=new RejectedStream(stamp,publication,invalid instanceof UnsupportedOperationException);
                throw invalid;
            }
            if(state.format!=format || state.size!=end || !Arrays.equals(state.chain,digest)){
                if(stamp!=null)invalidStream=new RejectedStream(stamp,publication,false);
                throw new IOException("event history");
            }
            invalidStream=null;
        }
        book=state;
        if(importing){
            // No head exists yet. Only finish the exact sealed import with all
            // original rows still present, and never infer a head from a log.
            if(inventory().size()!=state.heads.size())throw new IOException("changed opening inventory");
            for(var id:state.heads.keySet())checked(run(id));
            publishOpening();
        }else{
            book.published=true;
            publishView();
        }
        if(!pending.isEmpty() || !expired.isEmpty()){
            // The verified head may extend a previously missing prefix. Keep it
            // across projection failures so an older marker cannot hide a run.
            requiredHead=new RequiredHead(publication,state.slot,state.size,state.chain);
            // A paced read can encounter an unfinished projection. Check every
            // destination before rewriting any file while another is blocked.
            checkProjectionTarget(root.resolve("retained"));
            for(var change:pending)
                if(!progress(change.kind()))checkProjectionTarget(run(change.row().status().run()));
            for(var id:expired)checkProjectionTarget(run(id));
            project(pending,expired);
        }
        requiredHead=null;
    }
    private static void checkProjectionTarget(Path path)throws FileSystemException{
        if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS) && !Files.notExists(path,LinkOption.NOFOLLOW_LINKS))
            throw new FileSystemException(path.toString(),null,"blocked projection");
    }
    private void publishOpening()throws IOException{
        Files.move(root.resolve("importing"),root.resolve("published"),StandardCopyOption.ATOMIC_MOVE);
        syncDirectory();
        book.published=true;
        publishView();
    }
    // The lock generation tracks other writers. A damaged head or event file
    // can change independently, even while this owner holds a verified view.
    private Map<String,Object> streamVersion()throws IOException{
        return book.size==0?null:streamVersion(book.slot);
    }
    private Map<String,Object> streamVersion(int slot)throws IOException{
        if(!root.getFileSystem().supportedFileAttributeViews().contains("unix"))return null;
        return Files.readAttributes(events(slot),"unix:dev,ino,size,ctime,lastModifiedTime",LinkOption.NOFOLLOW_LINKS);
    }
    private void verifyPublication()throws Exception{
        if(!Arrays.equals(sealed(root.resolve("published")),headBytes(book,-1,List.of())))
            throw new IOException("changed publication");
        if(book.size==0)return;
        // A changed inode, length or change stamp invalidates the cached prefix.
        // Without a change stamp, always check the committed bytes. Ignore only
        // uncommitted suffix data, exactly as on a cold open.
        var current=streamVersion();
        if(current!=null && current.equals(book.streamVersion))return;
        var check=new Book();
        try(var log=stream(book.slot)){
            while(check.size<book.size)check.fold(next(log));
        }
        if(check.size!=book.size || !Arrays.equals(check.chain,book.chain))
            throw new IOException("changed committed events");
        book.streamVersion=current;
    }
    private void synchronizeView(FileChannel channel,AtomicBoolean waitingForStream)throws Exception{
        long current=revision(channel);
        if(generation!=current){
            cursors.clear();
            book=null;
            generation=current;
        }
        if(book!=null){
            if(book.published)verifyPublication();
            return;
        }
        try{
            load(waitingForStream!=null);
            if(book.published)book.streamVersion=streamVersion();
        }catch(Exception bad){
            book=null;
            if(waitingForStream!=null && requiredHead!=null)waitingForStream.set(true);
            throw bad;
        }
    }
    // The scan can save parsing, never a disk read. Both the ordered membership
    // and every sealed payload have to match under the publication lock.
    private boolean sameOpening(Book scan,List<Path> paths)throws Exception{
        if(scan.heads.size()!=paths.size())return false;
        var ordered=scan.heads.entrySet().iterator();
        for(var path:paths){
            var entry=ordered.next();
            if(!run(entry.getKey()).equals(path) || !Book.matches(entry.getValue(),sealed(path)))return false;
        }
        return true;
    }
    // Under the publication lock, bind every retained projection before checking
    // admission, expiry or receipt ownership. The signed writer had no index.
    private void collectOpeningState()throws Exception{
        if(Files.exists(root.resolve("published"),LinkOption.NOFOLLOW_LINKS))return;
        var paths=inventory();
        var scan=book.scan;
        book.scan=null;
        if(scan!=null && book.heads.isEmpty() && sameOpening(scan,paths)){
            book=scan;
            return;
        }
        var opening=new Book(watched);
        for(var path:paths){
            var data=sealed(path);
            var row=decode(path,data);
            book.verify(row,data);
            opening.fold(new Change(LEGACY,data,row));
        }
        book=opening;
    }
    // Compaction changes slots atomically. Only settled, uncredited, expired
    // runs leave the stream. All events for each survivor keep their order.
    private void compact(Set<UUID> expired)throws Exception{
        boolean legacy=Files.notExists(root.resolve("published"));
        if(legacy && (book.published || book.slot!=0 || !expired.isEmpty()))
            throw new IOException("incomplete opening");
        var replacement=legacy?book:new Book(watched);
        if(!legacy)replacement.slot=1-book.slot;
        Path target=events(replacement.slot);
        Path stage=Files.createTempFile(root,"compact-",".tmp");
        try{
            try(var channel=FileChannel.open(stage,WRITE);
                var out=new DataOutputStream(new BufferedOutputStream(Channels.newOutputStream(channel)))){
                if(legacy){
                    // The just-validated opening already contains every claim
                    // and the complete ordered chain. Reject a change between reads.
                    for(var entry:book.heads.entrySet()){
                        byte[] bytes=sealed(run(entry.getKey()));
                        if(!Book.matches(entry.getValue(),bytes))throw new IOException("changed opening projection");
                        append(out,LEGACY,bytes);
                    }
                }else if(book.size>0)try(var in=stream(book.slot)){
                    var check=new Book();
                    while(check.size<book.size){
                        var change=next(in);
                        check.fold(change);
                        if (progress(change.kind())) {
                            var id = switch (change.kind()) {
                                case DELIVERY_PROGRESS -> DeliveryJournal.run(change.payload());
                                case LEARNING_PROGRESS -> LearningEvent.decode(change.payload()).attempt().run();
                                case MODEL_INTENT -> CallEvent.decode(change.payload()).attempt().run();
                                case MODEL_RESULT -> ModelResultEvent.decode(change.payload()).attempt().run();
                                case LEARNED_TRIAL -> TrialEvent.decode(change.payload()).attempt().run();
                                case LEARNED_OPERATION -> LearnedTrialJournal.run(change.payload());
                                case LEARNED_ROUTE -> LearnedTrialJournal.singleReturnRun(change.payload());
                                case LEARNED_ARTIFACT -> ArtifactEvent.origin(change.payload());
                                case LEARNED_WORK -> WorkEvent.origin(change.payload());
                                case LEARNED_DEFECT -> DefectEvent.decode(change.payload()).request().run();
                                default -> throw new IOException("unrecognized progress record");
                            };
                            if (expired.contains(id)) continue;
                        } else if(change.kind()!=MEMBER && change.kind()!=METHOD && expired.contains(change.row().status().run())){
                            var record=Registration.enrollment(change.row());
                            if(record!=null && record.equals(book.members.get(record.actor())))change=record.checkpoint();
                            else if(change.row().status().reply().flatMap(CommandReply::observation)
                                    .filter(Cells.Result::trial).isPresent())
                                change=new Change(METHOD,change.payload(),change.row());
                            else continue;
                        }
                        replacement.fold(change);
                        append(out,change);
                    }
                    if(check.size!=book.size || !Arrays.equals(check.chain,book.chain)
                            || !replacement.methods.equals(book.methods) || !replacement.learnedArtifacts.equals(book.learnedArtifacts)
                            || !replacement.members.equals(book.members) || !replacement.lists.equals(book.lists))
                        throw new IOException("invalid pre-compaction stream");
                }
                out.flush();
                if(channel.position()!=replacement.size)throw new IOException("compaction offset");
                channel.force(true);
            }
            if(legacy)writeHead(root.resolve("importing"),replacement,-1,List.of());
            Files.move(stage,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            syncDirectory();
            book=replacement;
            if(legacy)publishOpening();
            else checkpoint(-1,expired);
            if(!expired.isEmpty())project(List.of(),expired);
        }finally{Files.deleteIfExists(stage);}
    }
    private void commit(List<Change> changes,long prior)throws Exception{
        try(var channel=FileChannel.open(events(book.slot),CREATE,WRITE,LinkOption.NOFOLLOW_LINKS);
            var out=new DataOutputStream(new BufferedOutputStream(Channels.newOutputStream(channel)))){
            // A suffix beyond the sealed head was never committed.
            if(channel.size()<prior)throw new IOException("short committed history");
            channel.truncate(prior);
            channel.position(prior);
            for(var event:changes)append(out,event);
            out.flush();
            if(channel.position()!=book.size)throw new IOException("event offset");
            channel.force(true);
        }
        checkpoint(prior,List.of());
        var view=published.heads();
        for(var event:changes){
            if(progress(event.kind()))continue;
            var id=event.row().status().run();
            view.put(id,book.heads.get(id));
        }
        publishView(view);
        project(changes,List.of());
    }

    private List<Path> inventory()throws Exception{return inventory(false);}
    private List<Path> inventory(boolean recovery)throws Exception{
        var files=new TreeSet<Path>();
        try(var stream=Files.list(root)){
            stream.filter(FileStore::runFile).limit(MAX_RUNS+1).forEach(files::add);
        }
        if(files.size()>MAX_RUNS)return new ArrayList<>(files);
        var ordered=new ArrayList<Path>();
        for(var id:book.heads.keySet()){
            var path=root.resolve(id+".run");
            if(!files.remove(path) && !recovery)throw new IOException("missing retained run");
            ordered.add(path);
        }
        // Only the opening import may discover runs from files. Ordinary reads
        // still report stray files, but recovery cannot give them authority.
        if(!recovery || !book.published)ordered.addAll(0,files);
        return ordered;
    }
    private ReadResult page(Optional<Scope> scope,long offset,int limit,boolean recovery,
            Map<UUID,Snapshot> damaged)throws IOException{
        Cursor cursor=offset==0?null:cursors.remove(offset);
        if(offset!=0 && (cursor==null || !cursor.scope().equals(scope)))
            return failed(ReadState.CONFLICT,Reason.STALE_OBSERVATION);
        List<Path> page;
        try{page=cursor==null?inventory(recovery):cursor.paths();}
        catch(FileSystemException error){throw error;}
        catch(Exception invalid){return failed(ReadState.CORRUPT,Reason.ARTIFACT_INVALID);}
        if(page.size()>MAX_RUNS)return failed(ReadState.UNAVAILABLE,Reason.STORAGE_LIMIT_REACHED);
        if(recovery && cursor==null && !book.published && book.heads.isEmpty())book.scan=new Book(watched);
        long view=cursor==null?generation:cursor.view();
        int index=cursor==null?0:cursor.offset();
        List<Snapshot> rows=new ArrayList<>();
        for(int i=0;i<limit && index<page.size();i++){
            var path=page.get(index++);
            try{
                var snap=checked(path,recovery);
                if(scope.isEmpty()||scope.get().equals(snap.scope()))rows.add(snap);
            }catch(FileSystemException e){
                return failed(ReadState.UNAVAILABLE,Reason.STORAGE_UNAVAILABLE);
            }catch(Exception e){
                // Ordinary reads still report damage. Startup may reserve one
                // position only if the verified history proves its identity.
                if(recovery){
                    var id=UUID.fromString(path.getFileName().toString().substring(0,36));
                    var head=book.heads.get(id);
                    if(head!=null && run(id).equals(path)){
                        // A refused ID stays private even when its projection is lost.
                        var fence=head.refused()
                            ?new Status(null,null,Phase.FENCED,List.of(),0,Optional.empty(),"run unavailable")
                            :Lifecycle.fenced(id,head.trace(),List.of(),0,Lifecycle.Fence.STORAGE);
                        var position=new Snapshot(head.scope(),head.epoch(),head.generation(),head.revision(),fence);
                        rows.add(position);
                        // Keep the lookup key inside this inventory. A private fence
                        // still has no run or trace on any status surface.
                        if(damaged!=null)damaged.put(id,position);
                        continue;
                    }
                }
                if(e instanceof UnsupportedOperationException)
                    return failed(ReadState.UNSUPPORTED_VERSION,Reason.ARTIFACT_INCOMPATIBLE);
                return failed(ReadState.CORRUPT,Reason.ARTIFACT_INVALID);
            }
        }
        long next=-1;
        if(index<page.size()){
            if(cursors.size()>=64)cursors.remove(cursors.keySet().iterator().next());
            next=++nextCursor;
            cursors.put(next,new Cursor(scope,index,page,view));
        }
        ReadState result=rows.isEmpty() && next<0 && offset==0?ReadState.MISSING:ReadState.FOUND;
        return new ReadResult(rows,next,Optional.empty(),view,result);
    }
    /** One bounded read under the same lock and verified publication as readRun.
     * A failed position remains reserved and does not hide a healthy neighbour. */
    private ReadResult restored(Map<UUID,Snapshot> positions){
        var rows=new ArrayList<Snapshot>();
        for(var item:positions.entrySet()){
            var id=item.getKey();
            var before=item.getValue();
            var head=book.heads.get(id);
            if(head==null || !before.scope().equals(head.scope()) || head.revision()<before.revision()
                    || head.epoch()<before.epoch() || head.generation()<before.generation())continue;
            if(before.status().run()==null ? !head.refused() : !head.trace().equals(before.status().trace()))continue;
            try{rows.add(checked(run(id)));}
            catch(Exception invalid){ /* Still absent, unreadable or different from committed history. */ }
        }
        return new ReadResult(rows,-1,Optional.empty(),generation,ReadState.FOUND);
    }
    public synchronized CompletionStage<ReadResult> read(Optional<Scope> scope,long offset,int limit){
        return read(scope,offset,limit,null,null,null);
    }
    /** Private recovery view. Never return a damaged row as a completed result. */
    public synchronized CompletionStage<ReadResult> recoveryPage(long offset,int limit){
        return recoveryPage(offset,limit,new AtomicBoolean());
    }
    public synchronized CompletionStage<ReadResult> recoveryPage(long offset,int limit,AtomicBoolean waitingForStream){
        return recoveryPage(offset,limit,waitingForStream,null);
    }
    public synchronized CompletionStage<ReadResult> recoveryPage(long offset,int limit,AtomicBoolean waitingForStream,
            Map<UUID,Snapshot> damaged){
        return read(Optional.empty(),offset,limit,null,Objects.requireNonNull(waitingForStream),damaged);
    }
    public synchronized CompletionStage<ReadResult> recheck(Map<UUID,Snapshot> positions){
        return read(Optional.empty(),0,positions.size(),null,null,new LinkedHashMap<>(positions));
    }
    /** Read only this run when settling a lost acknowledgement. */
    public synchronized CompletionStage<ReadResult> readRun(Scope scope,UUID run){
        return read(Optional.of(scope),0,1,run,null,null);
    }
    private CompletionStage<ReadResult> read(Optional<Scope> scope,long offset,int limit,UUID key,
            AtomicBoolean waitingForStream,Map<UUID,Snapshot> damaged){
        boolean recovery=waitingForStream!=null;
        pending=null;
        var out=export;
        long through=out==null?0:out.offered;
        return submit(()->{
            if(limit<1||limit>64||offset<0)return failed(ReadState.CONFLICT,Reason.REQUEST_INVALID);
            // The host records one page before requesting the next. Its end-of-tick
            // flush may still be behind this read. Drain on this same worker before
            // taking the storage lock, without consuming another queue position.
            if(recovery && offset!=0 && out!=null)out.beforePage(through);
            try{
                if(requiredHead==null)Files.createDirectories(root);
                try(var owner=claimDirectory();
                        var channel=requiredHead==null
                        ?FileChannel.open(root.resolve(".lock"),CREATE,READ,WRITE,LinkOption.NOFOLLOW_LINKS)
                        :FileChannel.open(root.resolve(".lock"),READ,WRITE,LinkOption.NOFOLLOW_LINKS);
                        var lock=channel.lock()){
                    try{
                        synchronizeView(channel,waitingForStream);
                        // Only a failed writer can arm this observation. Check the
                        // current append target after validating the published view.
                        if(denied && (recovery || key!=null || damaged!=null) && publicationAccess()){
                            denied=false;
                            accessRestorations++;
                        }
                        if(!recovery && damaged!=null)return restored(damaged);
                        if(key==null)return page(scope,offset,limit,recovery,damaged);
                        var path=run(key);
                        if(Files.notExists(path,LinkOption.NOFOLLOW_LINKS)){
                            if(book.heads.containsKey(key))throw new IOException("missing retained run");
                        }else{
                            var row=checked(path);
                            if(row.scope().equals(scope.orElseThrow()))
                                return new ReadResult(List.of(row),-1,Optional.empty(),generation,ReadState.FOUND);
                        }
                        return new ReadResult(List.of(),-1,Optional.empty(),generation,ReadState.MISSING);
                    }catch(UnsupportedOperationException unsupported){
                        return failed(ReadState.UNSUPPORTED_VERSION,Reason.ARTIFACT_INCOMPATIBLE);
                    }catch(NoSuchFileException missing){
                        return failed(ReadState.CORRUPT,Reason.ARTIFACT_INVALID);
                    }catch(FileSystemException transientFailure){
                        return failed(ReadState.UNAVAILABLE,Reason.STORAGE_UNAVAILABLE);
                    }catch(Exception bad){
                        return failed(ReadState.CORRUPT,Reason.ARTIFACT_INVALID);
                    }
                }
            }catch(java.nio.channels.OverlappingFileLockException busy){
                return failed(ReadState.CONFLICT,Reason.STALE_OBSERVATION);
            }catch(IOException error){
                return failed(ReadState.UNAVAILABLE,Reason.STORAGE_UNAVAILABLE);
            }
        });
    }
    private static Ack ack(Snapshot s,long expected,WriteState state){
        return ack(s,expected,s.revision(),state);
    }
    private static Ack ack(Snapshot s,long expected,long sequence,WriteState state){
        return new Ack(s.status().run(),s.scope(),s.epoch(),s.generation(),s.revision(),
            expected,sequence,state);
    }
    private void replace(Path target,byte[] data)throws Exception{
        publish(target,data);
        syncDirectory();
    }
    private void syncDirectory()throws IOException{
        try(var dir=FileChannel.open(root,READ)){dir.force(true);}
    }
    private record Prepared(Path temp,Path target,FileChannel channel){}
    private static final class Staging implements AutoCloseable {
        final Deque<Prepared> files=new ArrayDeque<>();
        public void close()throws IOException{
            // A failed write, force or rename leaves only our own unmoved files.
            IOException failure=null;
            for(var file:files){
                try{
                    try{file.channel().close();}
                    finally{Files.deleteIfExists(file.temp());}
                }catch(IOException e){
                    if(failure==null)failure=e;
                    else failure.addSuppressed(e);
                }
            }
            if(failure!=null)throw failure;
        }
    }
    private void publish(Path target,byte[] data)throws Exception{
        try(var batch=new Staging()){
            stage(batch,target,data);
            install(batch);
        }
    }
    private void stage(Staging batch,Path target,byte[] data)throws Exception{
        Path temp=root.resolve("pending-"+UUID.randomUUID()+".tmp");
        var bytes=ByteBuffer.allocate(data.length+32).put(data)
            .put(MessageDigest.getInstance("SHA-256").digest(data)).flip();
        // Create and write through one exclusive handle. A failed create
        // owns nothing, and a completed move leaves no temporary to remove.
        var channel=root.getFileSystem().supportedFileAttributeViews().contains("posix")
            ?FileChannel.open(temp,EnumSet.of(CREATE_NEW,WRITE),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            :FileChannel.open(temp,CREATE_NEW,WRITE);
        batch.files.add(new Prepared(temp,target,channel));
        while(bytes.hasRemaining())channel.write(bytes);
    }
    private static void install(Staging batch)throws IOException{
        for(var file:batch.files){
            file.channel().force(true);
            file.channel().close();
        }
        while(!batch.files.isEmpty()){
            var file=batch.files.element();
            Files.move(file.temp(),file.target(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            batch.files.remove();
        }
    }
    private static void invalidate(FileChannel channel)throws IOException{
        var bytes=ByteBuffer.allocate(Long.BYTES).putLong(Math.incrementExact(revision(channel))).flip();
        channel.position(0);
        while(bytes.hasRemaining())channel.write(bytes);
        channel.force(true);
    }
    private boolean closed(Path run){
        try{
            var status=checked(run).status();
            // The opening and terminal are evidence for the linked catalog decision.
            return !book.learnedDefects.containsKey(status.run())
                && book.calls.getOrDefault(status.run(), List.of()).stream().noneMatch(c -> c.attempt().repair().isPresent())
                && status.terminal().isPresent() && Lifecycle.visible(status).phase()==Phase.CLOSED &&
                status.terminal().get().effects().receipts().isEmpty();
        }
        catch(Exception unreadable){return false;}
    }
    /**
     * The retention rule: a world and mode keep at most MAX_RUNS run files. A new run that finds the store full
     * expires the oldest closed runs by last write, EXPIRY at a time. Unresolved and unreadable rows never expire.
     */
    private int room(FileChannel channel)throws Exception{
        List<Path> runs;
        try(var stream=Files.list(root)){runs=stream.filter(FileStore::runFile).limit(MAX_RUNS+1).toList();}
        int free=MAX_RUNS-Math.max(runs.size(),book.heads.size());
        if(free!=0)return Math.max(0,free);
        Map<Path,FileTime> written=new HashMap<>();
        for(var run:runs)written.put(run,Files.getLastModifiedTime(run,LinkOption.NOFOLLOW_LINKS));
        var oldest=new ArrayList<>(runs);
        oldest.sort(Comparator.comparing((Path run)->written.get(run)).thenComparing(Comparator.naturalOrder()));
        List<Path> expired=new ArrayList<>();
        for(var run:oldest){
            if(expired.size()==EXPIRY)break;
            if(closed(run))expired.add(run);
        }
        if(expired.isEmpty())return 0;
        invalidate(channel);
        cursors.clear();
        Set<UUID> removed=new HashSet<>();
        for(var file:expired)removed.add(UUID.fromString(file.getFileName().toString().substring(0,36)));
        // Record the complete opening state before retiring any legacy rows.
        if(Files.notExists(root.resolve("published")))compact(Set.of());
        compact(removed);
        return removed.size();
    }
    private record Write(Scope scope,Snapshot row,long expected,AtomicBoolean withdrawal,AtomicBoolean readDenied,Lifecycle.AdmissionOffer decision,byte armKind){
        boolean withdrawn(){return withdrawal!=null && withdrawal.get();}
        void deniedRead(){if(readDenied!=null)readDenied.set(true);}
    }
    // Only a physical read denial on a required file can be cleared by rereading it.
    private static boolean unreadable(Exception error,Path path){
        return error instanceof FileSystemException io && path.toString().equals(io.getFile())
            && Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS) && !Files.isReadable(path);
    }
    private enum Group { SINGLE, PREPARATION, DECISION, SETTLEMENT }
    private final class Batch {
        final Group group;
        final List<Write> offers=new ArrayList<>();
        final List<Ack> replies=new ArrayList<>();
        final List<Change> changes=new ArrayList<>();
        boolean publishing;
        long prior;
        int free;

        Batch(Group group){this.group=group;}

        Ack process(int index){
            // Detach on the one file worker. Never hold the submission monitor during I/O.
            if(index==0)synchronized(FileStore.this){if(pending==this)pending=null;}
            if(index==replies.size()){
                // A preceding prefix may have filled the store. Start another
                // publication only once those winners have their own durable head.
                changes.clear();
                publishing=false;
                free=-1;
                boolean verified=false;
                try{
                    Files.createDirectories(root);
                    try(var owner=claimDirectory();
                            var channel=FileChannel.open(root.resolve(".lock"),CREATE,READ,WRITE,LinkOption.NOFOLLOW_LINKS);
                            var lock=channel.lock()){
                        synchronizeView(channel,null);
                        verified=true;
                        collectOpeningState();
                        for(int i=index;i<offers.size();i++){
                            replies.add(write(channel,offers.get(i)));
                            if(publishing && free==0)break;
                        }
                        if(publishing){
                            commit(changes,prior);
                            book.streamVersion=streamVersion();
                            generation=revision(channel);
                        }
                    }
                }catch(java.nio.channels.OverlappingFileLockException busy){
                    fail(index,WriteState.CONFLICT);
                }catch(Exception error){
                    if(!publicationAccess())denied=true;
                    else if(!verified && (unreadable(error,root.resolve(".lock"))
                            || unreadable(error,root.resolve("published"))
                            || unreadable(error,events(0)) || unreadable(error,events(1))))
                        offers.forEach(Write::deniedRead);
                    // A failed check must not erase the last confirmed boundary.
                    if(verified)book=null;
                    cursors.clear();
                    fail(index,publishing?WriteState.UNCERTAIN:WriteState.FAILED);
                }
            }
            return replies.get(index);
        }
        void fail(int first,WriteState state){
            // A publication fault affects tentative winners, not rejected offers.
            for(int i=first;i<offers.size();i++){
                var request=offers.get(i);
                if(i<replies.size() && !replies.get(i).committed())continue;
                var failed=ack(request.row(),request.expected(),state);
                if(i==replies.size())replies.add(failed);
                else replies.set(i,failed);
            }
        }
        Ack write(FileChannel channel,Write request)throws Exception{
            var s=request.row();
            var scope=request.scope();
            long expected=request.expected();
            var id=s.status().run();
            var conflict=ack(s,expected,WriteState.CONFLICT);
            Path target=root.resolve(id+".run");
            Phase phase=s.status().phase();
            boolean preparing=expected==-1 && phase==Phase.RECONCILING && Lifecycle.refused(s.status());
            boolean deciding=request.decision()!=null;
            boolean start=expected==0 && (phase==Phase.ACTIVE || phase==Phase.PENDING);
            boolean opening=preparing || start && !deciding;
            boolean abort=expected==0 && phase==Phase.CLOSED && Lifecycle.refused(s.status());
            boolean refusing=expected==1 && phase==Phase.RECONCILING && Lifecycle.refused(s.status());
            boolean closing=abort || phase==Phase.CLOSED && (expected==1 || expected==2 && Lifecycle.refused(s.status()));
            boolean arming=request.armKind()!=0;
            boolean delivery=s.status().delivery().isPresent();
            boolean live=s.status().delivery().filter(result->result.live().isPresent()).isPresent();
            boolean learned = learningResult(s.status());
            if(!scope.equals(s.scope()) || (arming?expected!=1 || s.revision()!=1:expected+1!=s.revision()) ||
                    !(opening || start || closing || refusing || arming) || deciding && !start ||
                    s.status().terminal().isPresent()!=closing)return conflict;
            // The book already reflects earlier winners in this batch, while the
            // file still describes the preceding publication. Check both in order.
            var head=book.heads.get(id);
            if(opening ? head!=null : head==null || head.revision()!=expected)return conflict;
            if(delivery){
                boolean matches = nativeLearningResult(s.status()) || nativeWorkResult(s.status()) ? book.nativeLearningMatches(s)
                    : learnedRecovery(s.status()) ? book.learnedRecoveryMatches(s)
                    : live ? book.liveMatches(s) : book.recoveryMatches(s,false);
                if(!closing || !matches)return conflict;
            }else{
                if(!Book.pickupTransition(head,s,request.armKind()) || !Book.depositTransition(head,s,request.armKind()))
                    return conflict;
                if((closing || refusing) && (book.deliveries.containsKey(id) || book.learnedOpen.containsKey(id)))
                    return conflict;
            }
            if(head!=null && head.refused() && !deciding && !Lifecycle.refused(s.status()))return conflict;
            if(deciding && (head.epoch()!=s.epoch() || head.generation()!=s.generation()
                    || !s.status().stages().isEmpty() || s.status().remaining()!=400))return conflict;
            byte[] data;
            try{
                validate(s);
                // Historical sampled paths remain readable. Never accept a new path without its stop boundary.
                if(s.status().motion().filter(r->r.workSamples()<0 && !r.samples().isEmpty()).isPresent())
                    return conflict;
                if(closing && !Objects.equals(head.intent(),MotionCodec.ticket(s.status())) ||
                    s.status().motion().isPresent() && !closing && !deciding)return conflict;
                if(!delivery && closing && !Objects.equals(head.crop(),HarvestCodec.ticket(s.status())) ||
                    s.status().harvest().isPresent() && !closing && !deciding && !arming)return conflict;
                if (learned && (!closing || !book.learningMatches(s))) return conflict;
                if(commandResult(s.status()) && !learned){
                    if(head==null || head.phase()!=Phase.ACTIVE && head.intent()==null && head.crop()==null)return conflict;
                    var record=Registration.enrollment(s);
                    if(record!=null && !book.allowed(record))return conflict;
                    var cell=s.status().reply().flatMap(CommandReply::observation);
                    if(cell.isPresent() && !book.allows(cell.get()))return conflict;
                }
                data=encode(s);
                if(data.length+32>MAX_BYTES)return ack(s,expected,WriteState.FAILED);
                if(!delivery && Book.claims(s).stream().anyMatch(book::reserved))return conflict;
                if(!opening){
                    var old=checked(target);
                    if(old.revision()!=expected || !old.scope().equals(scope) || old.status().terminal().isPresent()
                        || old.generation()>s.generation() || old.epoch()>s.epoch()
                        || !old.status().trace().equals(s.status().trace()))return conflict;
                }else if(!Files.notExists(target,LinkOption.NOFOLLOW_LINKS))return conflict;
            }catch(Exception invalid){
                if(!opening && unreadable(invalid,target))request.deniedRead();
                return ack(s,expected,WriteState.FAILED);
            }
            // Only shared operations below this point can invalidate the batch.
            // Authority may have ended during the lock wait or the capacity check.
            if(opening){
                // Count both files and verified positions under this lock. Only
                // the first opening can compact, before adding any tentative row.
                if(request.withdrawn())return ack(s,expected,WriteState.FAILED);
                if(free<0)free=room(channel);
                if(free==0 || request.withdrawn())return ack(s,expected,WriteState.FAILED);
                free--;
            }
            // Claim only after the lock, validation and all local admission checks.
            // A timeout that takes this offer first prevents any later conversion.
            if(deciding && !request.decision().claim())return ack(s,expected,WriteState.FAILED);
            if(!publishing){
                if(Files.notExists(root.resolve("published"))){
                    if(book.heads.isEmpty())checkpoint(-1,List.of());
                    else compact(Set.of());
                }
                invalidate(channel);
                prior=book.size;
                publishing=true;
            }
            // A scoped continuation keeps its original ordered membership across
            // unrelated local publications. Same-scope and global views go stale.
            cursors.values().removeIf(c->c.scope().isEmpty() || c.scope().get().equals(scope));
            byte kind=nativeWorkResult(s.status())?LEARNED_WORK_DELIVERY:
                nativeLearningResult(s.status())?LEARNED_DELIVERY:learned?LEARNING_SETTLEMENT:
                learnedRecovery(s.status())?LEARNED_RECOVERY:
                live?DELIVERY_LIVE_SETTLEMENT:delivery?DELIVERY_RECOVERY:
                arming?request.armKind():preparing?PREPARE:
                deciding?ACCEPT:refusing?REFUSE:closing?SETTLE:phase==Phase.PENDING?ARM:START;
            var event=new Change(kind,data,s);
            book.fold(event);
            changes.add(event);
            // The deposit event is a second committed substep within request revision one.
            return ack(s,expected,kind==DEPOSIT?2:s.revision(),WriteState.COMMITTED);
        }
    }
    private Batch pending;
    /**
     * The world identity kept beside the runs, created on first use, so it survives a moved server directory.
     * It is never created beside stored runs, which would then belong to no world.
     */
    public synchronized CompletionStage<UUID> world(){
        pending=null;
        return submit(()->{
            Files.createDirectories(root);
            try(var owner=claimDirectory();
                    var channel=FileChannel.open(root.resolve(".lock"),CREATE,READ,WRITE,LinkOption.NOFOLLOW_LINKS);
                    var lock=channel.lock()){
                Path file=root.resolve("world");
                if(!Files.exists(file,LinkOption.NOFOLLOW_LINKS)){
                    try(var stream=Files.list(root)){
                        if(Files.exists(root.resolve("retained")) || Files.exists(root.resolve("published")) || stream.anyMatch(FileStore::runFile))throw new IOException("world identity missing beside stored runs");
                    }
                    var created=new ByteArrayOutputStream();
                    try(var out=new DataOutputStream(created)){uuid(out,UUID.randomUUID());}
                    replace(file,created.toByteArray());
                }
                byte[] data=sealed(file);
                if(data.length!=16)throw new IOException("invalid world identity");
                if(telemetryDirectory!=null && export==null){
                    try{export=new Export(root,telemetryDirectory);}
                    catch(IOException|RuntimeException e){throw new IllegalArgumentException("invalid telemetry configuration");}
                }
                try(var in=new DataInputStream(new ByteArrayInputStream(data))){
                    var id=uuid(in);
                    tasks=TaskDirectory.load(root.resolve("tasks.v1"),id);
                    operatorRepair=readRepairPermission();
                    catalog=new cc.knowledge.artifactstore.Real(root,id,tasks,this,this::methods,
                        this::permitsLearning,this::learnedState);
                    return id;
                }
            }
        });
    }
    public CompletionStage<Ack> compareAndSet(Scope scope,Snapshot s,long expected){
        if(s.status().reply().isPresent())return CompletableFuture.completedFuture(ack(s,expected,WriteState.CONFLICT));
        return offer(scope,s,expected,null,null,null);
    }
    public CompletionStage<Ack> prepare(Snapshot row,AtomicBoolean withdrawn){
        if(withdrawn instanceof Withdrawal flag)flag.lookup.bind(this);
        return offer(row.scope(),row,-1,withdrawn,null,null);
    }
    public CompletionStage<Ack> accept(Snapshot row,Lifecycle.AdmissionOffer decision){
        return offer(row.scope(),row,0,null,null,Objects.requireNonNull(decision));
    }
    public CompletionStage<Ack> settlement(Scope scope,Snapshot row,long expected,AtomicBoolean readDenied){
        if(row.status().reply().isPresent())return CompletableFuture.completedFuture(ack(row,expected,WriteState.CONFLICT));
        return offer(scope,row,expected,null,readDenied,null);
    }
    public CompletionStage<Ack> command(cc.Composition.CommandSave save,AtomicBoolean readDenied){
        var row=save.row();
        return offer(row.scope(),row,1,null,readDenied,null);
    }
    public CompletionStage<cc.execution.pickup.Contract.Confirmation> armPickup(cc.Composition.CommandSave save){
        var row=save.row();
        var ticket=row.status().pickup().orElseThrow().ticket();
        return offer(row.scope(),row,1,null,null,null,PICKUP)
            .thenApply(ack->new cc.execution.pickup.Contract.Confirmation(ticket,ack));
    }
    public CompletionStage<cc.execution.deposit.Contract.TransferConfirmation> armDeposit(cc.Composition.CommandSave save){
        var row=save.row();
        var transfer=row.status().deposit().orElseThrow().ticket();
        return offer(row.scope(),row,1,null,null,null,DEPOSIT)
            .thenApply(ack->new cc.execution.deposit.Contract.TransferConfirmation(transfer,ack));
    }
    public CompletionStage<Ack> prepareLearning(Learning.Preparation prepared) {
        return learning(new LearningEvent(prepared, null), false);
    }

    public CompletionStage<Ack> activateLearning(Learning.Activation active) {
        return learning(new LearningEvent(active.preparation(), active), false);
    }

    public CompletionStage<Ack> readLearning(Learning.Preparation prepared) {
        return learning(new LearningEvent(prepared, null), true);
    }

    public CompletionStage<Ack> readLearning(Learning.Activation active) {
        return learning(new LearningEvent(active.preparation(), active), true);
    }

    public CompletionStage<Ack> prepareModelCall(Learning.Call call) {
        return learning(new CallEvent(call), false);
    }

    public CompletionStage<Ack> readModelCall(Learning.Call call) {
        return learning(new CallEvent(call), true);
    }

    public CompletionStage<Ack> saveModelResult(Learning.Result result) {
        return learning(new ModelResultEvent(result), false);
    }

    public CompletionStage<Ack> admitLearned(LearnedArtifact.Offer offer) {
        return learning(new ArtifactEvent(offer), false);
    }

    public CompletionStage<Ack> readLearnedAdmission(LearnedArtifact.Offer offer) {
        return learning(new ArtifactEvent(offer), true);
    }

    public static boolean matchesLearnedAdmission(LearnedArtifact.Offer offer, Ack acknowledgement) {
        return acknowledgement != null
            && acknowledgement.equals(learningAck(new ArtifactEvent(offer), acknowledgement.state()));
    }

    public enum TeachingResult { UNPUBLISHED, ADMITTED, QUARANTINED }

    /** Read one published view. Another trial for the same skill cannot confirm this delivery. */
    public Optional<TeachingResult> teachingResult(Scope scope,Status status){
        var view=published;
        if(view==null || status.phase()!=Phase.CLOSED || status.run()==null)return Optional.empty();
        var head=view.heads().get(status.run());
        if(head==null || head.teaching()==null || head.refused() || head.phase()!=Phase.CLOSED
                || !head.scope().equals(scope) || !head.trace().equals(status.trace()))return Optional.empty();
        var state=view.learnedMethods().get(head.teaching());
        if(state!=null && state.successor().filter(a -> a.firstTrial().equals(status.run())).isPresent())
            return Optional.of(TeachingResult.ADMITTED);
        if(state==null || !state.original().firstTrial().equals(status.run()))
            return Optional.of(TeachingResult.UNPUBLISHED);
        return Optional.of(state.defect().isPresent()?TeachingResult.QUARANTINED:TeachingResult.ADMITTED);
    }

    private State learnedState(cc.contract.Lookup.Key key) {
        var view = published;
        return view == null ? null : view.learnedMethods().get(key);
    }

    /** Classifies this exact work claim. Authority and the live lease are checked on every turn. */
    public boolean usesRepairedMethod(LearnedWork work) {
        var state = learnedState(work.key());
        return state != null && state.revision() == work.catalogRevision()
            && state.successor().filter(work::binds).isPresent();
    }

    public CompletionStage<Ack> learnedDefect(Defect defect, boolean readOnly) {
        return learning(new DefectEvent(defect), readOnly);
    }

    public static boolean matchesLearnedDefect(Defect defect, Ack acknowledgement) {
        return acknowledgement != null
            && acknowledgement.equals(learningAck(new DefectEvent(defect), acknowledgement.state()));
    }

    public CompletionStage<Ack> openLearnedTrial(Learning.Trial trial) {
        return learning(new TrialEvent(trial), false);
    }

    public CompletionStage<Ack> readLearnedTrial(Learning.Trial trial) {
        return learning(new TrialEvent(trial), true);
    }

    public CompletionStage<Ack> openLearnedWork(LearnedWork work, boolean readOnly) {
        return learning(new WorkEvent(work), readOnly);
    }

    public CompletionStage<Ack> readModelResult(Learning.Result result) {
        return learning(new ModelResultEvent(result), true);
    }

    public CompletionStage<Ack> learnedPair(LearnedExecution execution, BatchRoute.PairedTrip pair, boolean readOnly) {
        return learning(new NativeStepEvent(execution, new LearnedTrialJournal.BindPair(pair)), readOnly);
    }

    public CompletionStage<Ack> learnedRoute(LearnedExecution execution, BatchRoute.SingleReturn route, boolean readOnly) {
        return learning(new NativeRouteEvent(execution, route), readOnly);
    }

    public CompletionStage<Ack> learnedAction(Learning.Trial trial, LearnedTrial.Action action, boolean readOnly) {
        return learnedAction((LearnedExecution) trial, action, readOnly);
    }

    public CompletionStage<Ack> learnedAction(LearnedExecution execution, LearnedTrial.Action action, boolean readOnly) {
        return learning(new NativeStepEvent(execution, new LearnedTrialJournal.Arm(action)), readOnly);
    }

    public CompletionStage<Ack> learnedResult(Learning.Trial trial, LearnedTrial.Result result, boolean readOnly) {
        return learnedResult((LearnedExecution) trial, result, readOnly);
    }

    public CompletionStage<Ack> learnedResult(LearnedExecution execution, LearnedTrial.Result result, boolean readOnly) {
        return learning(new NativeStepEvent(execution, new LearnedTrialJournal.Report(result)), readOnly);
    }

    public CompletionStage<Ack> learnedCondition(Learning.Trial trial, LearnedTrial.Condition condition, boolean readOnly) {
        return learnedCondition((LearnedExecution) trial, condition, readOnly);
    }

    public CompletionStage<Ack> learnedCondition(LearnedExecution execution, LearnedTrial.Condition condition, boolean readOnly) {
        return learning(new NativeStepEvent(execution, new LearnedTrialJournal.Condition(condition)), readOnly);
    }

    private boolean permitsLearningRecord(ExecutionRecord event) {
        var request = event.request();
        var format = tasks.learningFormat(request.grant()).orElse(null);
        if (format == null) return false;
        if (event instanceof LearningRecord row && row.attempt().repair().isPresent()
            && !(row instanceof ModelResultEvent) && !currentRepairPermission(row.attempt())) return false;
        if (event instanceof NativeStepEvent step && step.step() instanceof LearnedTrialJournal.Arm
            && step.execution() instanceof Learning.Trial trial && trial.attempt().repair().isPresent()
            && !currentRepairPermission(trial.attempt())) return false;
        if (event instanceof CallEvent call && call.call().format() != format
            || event instanceof ModelResultEvent result && result.result().call().format() != format) return false;
        if ((event instanceof WorkEvent || event instanceof ArtifactEvent || event instanceof DefectEvent)
            && format != Format.SEQUENTIAL) return false;

        boolean trainingEffect = event instanceof TrialEvent || event instanceof ArtifactEvent
            || event instanceof LearningEvent stage && stage.prepared().stage() == Learning.Stage.DELIVER
            || event instanceof NativeStepEvent step && step.execution() instanceof Learning.Trial
            || event instanceof NativeRouteEvent;
        if (!trainingEffect) return format == Format.SEQUENTIAL || permitsLearningTrial(request, format);
        var results = book.modelResults.getOrDefault(request.run(), List.of());
        return !results.isEmpty() && results.getLast().result().call().format() == format
            && permitsLearningTrial(request, format);
    }

    public CompletionStage<Ack> learnedInventoryTransfer(LearnedExecution execution, LearnedTrial.Result inventory,
                                                          LearnedTrial.Action transfer, boolean readOnly) {
        var intent = new NativeStepEvent(execution, new LearnedTrialJournal.Arm(transfer));
        // A later, independently confirmed transfer must never satisfy a joint readback.
        if (!inventory.foldsReadGuard() || inventory.action().operation() != Operation.INVENTORY
            || !(inventory.evidence() instanceof LearnedTrial.Inventory read) || !read.scoped()
            || transfer.operation() != Operation.TRANSFER || transfer.ordinal() != inventory.action().ordinal() + 2
            || transfer.observed() != inventory.observed()) {
            return CompletableFuture.completedFuture(learningAck(intent, WriteState.CONFLICT));
        }
        var report = new NativeStepEvent(execution, new LearnedTrialJournal.Report(inventory));
        return learning(intent, readOnly, report);
    }

    public CompletionStage<Ack> learnedCropHarvest(LearnedExecution execution, LearnedTrial.Result crop,
                                                    LearnedTrial.Action harvest, boolean readOnly) {
        var intent = new NativeStepEvent(execution, new LearnedTrialJournal.Arm(harvest));
        if (!crop.foldsReadGuard() || crop.action().operation() != Operation.OBSERVE
            || !(crop.evidence() instanceof LearnedTrial.Crop) || harvest.operation() != Operation.HARVEST
            || harvest.ordinal() != crop.action().ordinal() + 2 || harvest.observed() != crop.observed()) {
            return CompletableFuture.completedFuture(learningAck(intent, WriteState.CONFLICT));
        }
        return learning(intent, readOnly, new NativeStepEvent(execution, new LearnedTrialJournal.Report(crop)));
    }

    public CompletionStage<Ack> learnedContactPickup(LearnedExecution execution, LearnedTrial.Condition contact,
                                                      LearnedTrial.Action pickup, boolean readOnly) {
        var intent = new NativeStepEvent(execution, new LearnedTrialJournal.Arm(pickup));
        if (contact.contactedDrop().isEmpty() || pickup.operation() != Operation.PICKUP
            || pickup.ordinal() != contact.ordinal() + 1 || pickup.observed() != contact.observed()) {
            return CompletableFuture.completedFuture(learningAck(intent, WriteState.CONFLICT));
        }
        return learning(intent, readOnly, new NativeStepEvent(execution, new LearnedTrialJournal.Condition(contact)));
    }

    private CompletionStage<Ack> learning(ExecutionRecord event, boolean readOnly) {
        return learning(event, readOnly, null);
    }

    private boolean permitsAdjacentArm(NativeStepEvent report, ExecutionRecord event) {
        if (!(event instanceof NativeStepEvent step) || !(step.step() instanceof LearnedTrialJournal.Arm arm)
            || !report.execution().equals(step.execution()) || !permitsLearningRecord(report)
            || !book.allowsLearning(report) || step.reservations().stream().anyMatch(book::reserved)) return false;
        var trial = book.learnedProgress.get(report.request().run());
        var action = arm.value();
        if (report.step() instanceof LearnedTrialJournal.Condition contact) {
            return trial.adjacentPickup(contact.value(), action.identity()).filter(action::equals).isPresent();
        }
        if (!(report.step() instanceof LearnedTrialJournal.Report observation)) return false;
        var proposed = action.operation() == Operation.HARVEST
            ? trial.adjacentHarvest(observation.value(), action.identity())
            : trial.adjacentTransfer(observation.value(), action.identity());
        return proposed.filter(action::equals).isPresent();
    }

    private synchronized CompletionStage<Ack> learning(ExecutionRecord event, boolean readOnly, NativeStepEvent report) {
        pending = null;
        var attempt = event.request();
        return submit(() -> {
            boolean committing = false;
            try (var owner = claimDirectory();
                 var channel = FileChannel.open(root.resolve(".lock"), READ, WRITE, LinkOption.NOFOLLOW_LINKS);
                 var lock = channel.lock()) {
                synchronizeView(channel, null);
                var head = book.heads.get(attempt.run());
                if (head == null || !head.scope().equals(attempt.scope())) return learningAck(event, WriteState.CONFLICT);
                checked(run(attempt.run()));
                if (!readOnly && !(event instanceof ArtifactEvent) && !(event instanceof DefectEvent)
                    && !book.learningOpen(attempt)) {
                    return learningAck(event, WriteState.CONFLICT);
                }
                var saved = book.learningReadback(event);
                if (saved != null) {
                    boolean exact = saved.equals(event) && (report == null || report.equals(book.learningReadback(report)));
                    return learningAck(event, exact ? WriteState.COMMITTED : WriteState.CONFLICT);
                }
                if (readOnly || !book.published || !permitsLearningRecord(event)
                    || !eligible(attempt.scope(), attempt.grant().actor())
                    || !(report == null ? book.allowsLearning(event) : permitsAdjacentArm(report, event))) {
                    return learningAck(event, WriteState.CONFLICT);
                }
                var change = new Change(event.kind(), event.encode(), null);
                var changes = report == null ? List.of(change)
                    : List.of(new Change(report.kind(), report.encode(), null), change);
                long prior = book.size;
                long end = prior;
                for (var frame : changes) end += 5L + frame.payload().length;
                if (end > LOG_LIMIT) return learningAck(event, WriteState.FAILED);
                invalidate(channel);
                committing = true;
                // Replay validates each original frame in sequence. The published head covers the pair together.
                for (var frame : changes) book.fold(frame);
                commit(changes, prior);
                book.streamVersion = streamVersion();
                generation = revision(channel);
                cursors.values().removeIf(cursor -> cursor.scope().isEmpty()
                    || cursor.scope().get().equals(attempt.scope()));
                return learningAck(event, WriteState.COMMITTED);
            } catch (java.nio.channels.OverlappingFileLockException busy) {
                // This did not establish the intended record or its absence.
                return learningAck(event, readOnly ? WriteState.UNCERTAIN : WriteState.CONFLICT);
            } catch (Exception failure) {
                if (committing) {
                    book = null;
                    cursors.clear();
                }
                if (!publicationAccess()) denied = true;
                return learningAck(event, committing || readOnly ? WriteState.UNCERTAIN : WriteState.FAILED);
            }
        });
    }

    private static Ack learningAck(ExecutionRecord event, WriteState state) {
        var attempt = event.request();
        return new Ack(attempt.run(), attempt.scope(), attempt.epoch(), attempt.generation(), attempt.revision(),
            attempt.revision(), event.position(), state);
    }

    public CompletionStage<Ack> declareDelivery(Demand demand){
        return declareDelivery(demand,List.of());
    }
    public CompletionStage<Ack> declareDelivery(Demand demand,List<Stage> route){
        var ordered=List.copyOf(route);
        return writeDelivery(demand,1,()->DeliveryJournal.declare(demand,ordered));
    }
    public CompletionStage<Ack> recordDelivery(Demand demand,TransferReport report){
        return writeDelivery(demand,2,()->{
            var armed=book.heads.get(demand.run()).deposit();
            if(!report.ticket().equals(armed) || report.delivered()!=1)
                throw new IllegalArgumentException("receipt does not match the armed deposit");
            return DeliveryJournal.receipt(demand.run(),report);
        });
    }
    public CompletionStage<Ack> reserveDelivery(Continuation next){
        return writeDelivery(next.demand(),3,()->DeliveryJournal.reserve(next));
    }
    public CompletionStage<Ack> armFollowingPickup(Continuation next,cc.execution.pickup.Contract.Ticket pickup){
        return writeFollowing(next,DeliveryJournal.LATER_PICKUP,
            prior->DeliveryJournal.laterPickup(next.demand().run(),pickup));
    }
    public CompletionStage<Ack> armFollowingDeposit(Continuation next,TransferTicket transfer){
        return writeFollowing(next,DeliveryJournal.LATER_DEPOSIT,prior->{
            if(prior.later().filter(leg->leg.pickup().equals(transfer.pickup().ticket())).isEmpty())
                throw new IllegalArgumentException("transfer does not match the later pickup");
            return DeliveryJournal.laterDeposit(next.demand().run(),transfer);
        });
    }
    public CompletionStage<Ack> recordFollowingDeposit(Continuation next,TransferReport report){
        return writeFollowing(next,DeliveryJournal.LATER_RECEIPT,prior->{
            if(report.delivered()!=1 ||
                    prior.later().flatMap(DeliveryProgress.Later::deposit).filter(report.ticket()::equals).isEmpty())
                throw new IllegalArgumentException("receipt does not match the later transfer");
            return DeliveryJournal.laterReceipt(next.demand().run(),report);
        });
    }
    @FunctionalInterface private interface FollowingEncoding {
        byte[] encode(DeliveryProgress prior)throws IOException;
    }
    private CompletionStage<Ack> writeFollowing(Continuation next,int position,FollowingEncoding encoding){
        return writeDelivery(next.demand(),position,()->{
            var prior=book.deliveries.get(next.demand().run());
            if(prior==null || prior.following().filter(next::equals).isEmpty())
                throw new IllegalArgumentException("missing exact later source reservation");
            return encoding.encode(prior);
        });
    }
    public synchronized CompletionStage<Optional<DeliveryProgress>> deliveryProgress(Scope scope,UUID id){
        pending=null;
        return submit(()->{
            try(var owner=claimDirectory();
                var channel=FileChannel.open(root.resolve(".lock"),READ,WRITE,LinkOption.NOFOLLOW_LINKS);
                var lock=channel.lock()){
                synchronizeView(channel,null);
                var progress=book.deliveries.get(id);
                if(progress==null || !progress.demand().scope().equals(scope))return Optional.empty();
                checked(run(id));
                return Optional.of(progress);
            }
        });
    }
    private boolean declaredAuthority(Demand demand){
        return eligible(demand.scope(),demand.grant().actor()) && tasks.policy(demand.grant())
            .filter(policy->policy.pin().equals(demand.pin()))
            .flatMap(Cells.Policy::proposal).filter(Cells.Program::repeatsDelivery).isPresent();
    }
    private static Ack deliveryAck(Demand demand,int position,WriteState state){
        return new Ack(demand.run(),demand.scope(),demand.epoch(),demand.generation(),1,1,position,state);
    }
    private synchronized CompletionStage<Ack> writeDelivery(Demand demand,int position,Callable<byte[]> encode){
        pending=null;
        return submit(()->{
            boolean publishing=false;
            try(var owner=claimDirectory();
                var channel=FileChannel.open(root.resolve(".lock"),READ,WRITE,LinkOption.NOFOLLOW_LINKS);
                var lock=channel.lock()){
                synchronizeView(channel,null);
                var conflict=deliveryAck(demand,position,WriteState.CONFLICT);
                var head=book.heads.get(demand.run());
                if(head==null || !head.scope().equals(demand.scope()) || head.revision()!=1 || head.phase()!=Phase.PENDING)
                    return conflict;
                checked(run(demand.run()));
                if(!book.published)return conflict;
                var prior=book.deliveries.get(demand.run());
                if(prior!=null && !prior.demand().equals(demand))return conflict;
                byte[] data;
                try{data=encode.call();}
                catch(IllegalArgumentException refused){return conflict;}
                if(prior!=null && position<=prior.sequence())
                    return DeliveryJournal.matches(data,prior,position)
                        ?deliveryAck(demand,position,WriteState.COMMITTED):conflict;
                if((position==1 || position==3 || position==DeliveryJournal.LATER_PICKUP ||
                        position==DeliveryJournal.LATER_DEPOSIT) && !declaredAuthority(demand))return conflict;
                if(data.length+32>MAX_BYTES || book.size+5L+data.length>LOG_LIMIT)
                    return deliveryAck(demand,position,WriteState.FAILED);
                try{
                    var next=book.verifyDelivery(data);
                    if(!next.demand().equals(demand) || next.sequence()!=position)return conflict;
                }catch(IOException|IllegalArgumentException refused){
                    return conflict;
                }
                var change=new Change(DELIVERY_PROGRESS,data,null);
                long original=book.size;
                invalidate(channel);
                publishing=true;
                book.fold(change);
                commit(List.of(change),original);
                book.streamVersion=streamVersion();
                generation=revision(channel);
                cursors.values().removeIf(cursor->cursor.scope().isEmpty() || cursor.scope().get().equals(demand.scope()));
                return deliveryAck(demand,position,WriteState.COMMITTED);
            }catch(java.nio.channels.OverlappingFileLockException busy){
                return deliveryAck(demand,position,WriteState.CONFLICT);
            }catch(Exception error){
                if(publishing){
                    book=null;
                    cursors.clear();
                }
                if(!publicationAccess())denied=true;
                return deliveryAck(demand,position,publishing?WriteState.UNCERTAIN:WriteState.FAILED);
            }
        });
    }
    private CompletionStage<Ack> offer(Scope scope,Snapshot s,long expected,
            AtomicBoolean withdrawn,AtomicBoolean readDenied,Lifecycle.AdmissionOffer decision){
        return offer(scope,s,expected,withdrawn,readDenied,decision,(byte)0);
    }
    private synchronized CompletionStage<Ack> offer(Scope scope,Snapshot s,long expected,
            AtomicBoolean withdrawn,AtomicBoolean readDenied,Lifecycle.AdmissionOffer decision,byte armKind){
        // Share barriers only within one phase already in the queue. A private
        // close and an acceptance both use revision 0, but must never share a head.
        Group group=Group.SINGLE;
        if(armKind!=0)group=Group.SINGLE;
        else if(decision!=null)group=Group.DECISION;
        else if(expected==-1)group=Group.PREPARATION;
        else if(expected==1 || (expected==0 || expected==2) && s.status().phase()==Phase.CLOSED)
            group=Group.SETTLEMENT;
        var batch=pending!=null && pending.group==group?pending:new Batch(group);
        int index=batch.offers.size();
        var result=submit(()->batch.process(index));
        if(!result.isCompletedExceptionally())batch.offers.add(new Write(scope,s,expected,withdrawn,readDenied,decision,armKind));
        pending=group!=Group.SINGLE && batch.offers.size()<64?batch:null;
        return result;
    }

    // The release host can only use the sink opened by its own file worker.
    public Recorder recorder(Mode mode){
        return export==null?null:new Recorder(export,mode);
    }
    // Coalesce a tick's events into at most one bounded job, behind any durable writes.
    public void flushTelemetry(){
        Export out=export;
        if(out!=null && !out.queue.isEmpty() && (flushing==null || flushing.isDone())){
            long through=out.offered;
            flushing=submit(()->{out.flush(through);return null;});
        }
    }
    // Count only accepted jobs. The worker must reacquire this monitor before
    // completing, so only an immediate queue refusal can be done on submission.
    private int outstanding;
    private synchronized <T> CompletableFuture<T> submit(Callable<T> job){
        var result=worker.enqueue(()->{
            try{return job.call();}
            finally{
                boolean last;
                synchronized(FileStore.this){last=--outstanding==0 && closing;}
                if(last)finishClose();
            }
        });
        if(!result.isCompletedExceptionally())outstanding++;
        return result;
    }
    private void finishClose(){
        try{
            if(export!=null)export.finish();
            if(drain!=null)drain.complete(null);
        }catch(Exception failure){
            drain.completeExceptionally(failure);
        }finally{
            if(lastClaim!=null)LocalOwner.active.remove(lastClaim.directory,lastClaim);
            released.countDown();
        }
    }
    // Never wait on the host. When the queue is full the last accepted job
    // performs the finalization itself, without requiring a 97th queue slot.
    public synchronized void beginClose(){
        if(closing)return;
        closing=true;
        if(telemetryDirectory!=null)drain=new CompletableFuture<>();
        if(outstanding!=0){
            if(lastClaim!=null)LocalOwner.active.putIfAbsent(lastClaim.directory,lastClaim);
        }else if(drain!=null){
            worker.enqueue(()->{finishClose();return null;});
        }else released.countDown();
        worker.close();
    }
    public void close(){
        beginClose();
        // The server waits for its last batch only at SERVER_STOPPED.
        try {
            if (drain != null) {
                drain.get(DRAIN_SECONDS, TimeUnit.SECONDS);
            } else if (!released.await(DRAIN_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("store shutdown failed");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException failure) {
            throw new IllegalStateException("telemetry shutdown failed");
        }
    }
    private final class Export implements Recorder.RecoverySink {
        private static final int CAPACITY=64;
        private final ArrayBlockingQueue<Event> queue=new ArrayBlockingQueue<>(CAPACITY);
        private final byte[] secret;
        private final BufferedWriter writer;
        private long drops;
        private volatile boolean failed;

        Export(Path root,Path directory)throws IOException{
            // server() stores runs under <world>/cognitivecraft/<mode>.
            Path world=root.getParent().getParent().toRealPath();
            if(!directory.isAbsolute() || !directory.toRealPath().equals(directory)
                    || directory.startsWith(world) || directory.startsWith(root.toRealPath()))
                throw new IOException();
            Path key=directory.resolve("key.bin");
            var folder=privateAttributes(directory);
            var file=privateAttributes(key);
            if(!folder.isDirectory() || !file.isRegularFile() || !file.owner().equals(folder.owner())
                    || !folder.owner().equals(Files.getOwner(root)) || file.size()!=32
                    || !Files.getAttribute(key,"unix:nlink",LinkOption.NOFOLLOW_LINKS).equals(1))
                throw new IOException();
            try(var in=Files.newInputStream(key,READ,LinkOption.NOFOLLOW_LINKS)){
                secret=in.readNBytes(33);
                if(secret.length!=32)throw new IOException();
            }
            var restricted=PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
            var channel=Files.newByteChannel(directory.resolve("events-"+UUID.randomUUID()+".tsv"),
                Set.of(CREATE_NEW,WRITE,LinkOption.NOFOLLOW_LINKS),restricted);
            writer=new BufferedWriter(Channels.newWriter(channel,StandardCharsets.UTF_8));
        }
        private static PosixFileAttributes privateAttributes(Path path)throws IOException{
            var attrs=Files.readAttributes(path,PosixFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            if(!PosixFilePermissions.fromString("rwx------").containsAll(attrs.permissions()))
                throw new IOException();
            return attrs;
        }
        public byte[] key(){return secret.clone();}
        // The host numbers accepted ordinary events. A worker flush must not
        // overtake an interruption by consuming a later ordinary event.
        private long offered,written;
        public boolean offer(Event event){
            if(failed || !queue.offer(event))return false;
            offered++;
            return true;
        }
        public void dropped(){drops++;}

        private RecoveryJob tail;
        public boolean interrupted(Recorder.Closure outcome){
            synchronized(FileStore.this){
                if(failed || closing)return false;
                if(tail==null || tail.through!=offered || tail.rows.size()==CAPACITY/3){
                    var job=new RecoveryJob(offered);
                    if(submit(job).isCompletedExceptionally())return false;
                    tail=job;
                }
                tail.rows.add(outcome);
                return true;
            }
        }
        // One bounded job produces up to 63 decisions directly on the file
        // worker. Never hold the submission monitor while writing.
        private final class RecoveryJob implements Callable<Void> {
            final long through;
            final List<Recorder.Closure> rows=new ArrayList<>(CAPACITY/3);
            RecoveryJob(long through){this.through=through;}
            public Void call()throws IOException{
                synchronized(FileStore.this){if(tail==this)tail=null;}
                if(failed)return null;
                try{
                    drainThrough(through);
                    for(var outcome:rows){
                        write(outcome.recovery());
                        write(outcome.terminal());
                        write(outcome.finish());
                    }
                    writer.flush();
                }catch(IOException|RuntimeException failure){failed=true;throw failure;}
                return null;
            }
        }

        private static String row(Event event){
            return switch(event){
                case Span s -> String.join("\t","Span",""+s.version(),s.run(),s.trace(),s.span(),s.parent(),
                    s.component().name(),""+s.depth(),s.binding().name(),s.choice(),""+s.ticks(),""+s.millis(),
                    s.outcome(),""+s.simulated(),""+s.previewOnly());
                case Decision d -> String.join("\t","Decision",""+d.version(),d.run(),d.trace(),d.component(),
                    d.point(),String.join(",",d.options()),d.selection(),d.reason(),""+d.ruleVersion(),""+d.simulated());
            };
        }
        private void write(Event event)throws IOException{
            writer.write(row(event));
            writer.write('\n');
        }
        private void drainThrough(long through)throws IOException{
            while(written<through){
                write(queue.remove());
                written++;
            }
        }
        private void flush(long through)throws IOException{
            try{
                drainThrough(through);
                writer.flush();
            }catch(IOException|RuntimeException e){failed=true;throw e;}
        }
        private void beforePage(long through){
            if(failed || written>=through)return;
            try{flush(through);}
            catch(IOException|RuntimeException unavailable){
                // Keep export failure visible at shutdown, independent of recovery.
                failed=true;
            }
        }
        private void finish()throws IOException{
            try(writer){
                if(failed)throw new IOException();
                flush(offered);
                writer.write("drops\t"+drops+"\n");
            }finally{Arrays.fill(secret,(byte)0);}
        }
    }
}
