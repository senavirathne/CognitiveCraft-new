package cc.adapter;

import cc.contract.Ports.Storage;
import cc.contract.Ports.Telemetry;
import cc.platform.Recorder;
import cc.contract.Types.*;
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
import static java.nio.file.StandardOpenOption.*;

public final class FileStore implements Storage {
    private final Path root;
    private final StorageWorker worker=new StorageWorker();
    private record Cursor(Optional<Scope> scope,int offset) {}
    private final Map<Long,Cursor> cursors=new LinkedHashMap<>();
    private List<Path> page;
    private long generation=-1;
    private long nextCursor;
    private static final int MAX_BYTES=65536;
    private static final int MAX_RUNS=8192,EXPIRY=MAX_RUNS/8;
    private static boolean runFile(Path path){return path.getFileName().toString().endsWith(".run");}
    private final Path telemetryDirectory;
    private volatile Export export;
    private CompletableFuture<Void> flushing,drain;
    private boolean closing;
    public FileStore(Path root){this(root,null);}
    private FileStore(Path root,Path telemetryDirectory){
        this.root=root.toAbsolutePath().normalize();
        this.telemetryDirectory=telemetryDirectory;
    }
    public static FileStore server(Path world,Mode mode,String directory){
        Path root=world.resolve("cognitivecraft").resolve(mode.name().toLowerCase(Locale.ROOT));
        return new FileStore(root,directory==null?null:Path.of(directory));
    }
    private static void uuid(DataOutputStream out,UUID id)throws IOException{
        out.writeLong(id.getMostSignificantBits());out.writeLong(id.getLeastSignificantBits());
    }
    private static UUID uuid(DataInputStream in)throws IOException{return new UUID(in.readLong(),in.readLong());}
    private static byte[] encode(Snapshot s)throws IOException{
        var buf=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(buf)){
            var scope=s.scope();var status=s.status();
            var terminal=status.terminal();
            boolean extended=terminal.isPresent() && (!terminal.get().effects().equals(Lifecycle.NONE)
                || terminal.get().last().isPresent());
            out.writeInt(extended?2:1);
            uuid(out,scope.world());uuid(out,scope.principal());uuid(out,scope.domain());out.writeUTF(scope.mode().name());
            out.writeLong(s.epoch());out.writeLong(s.generation());out.writeLong(s.revision());
            uuid(out,status.run());uuid(out,status.trace());out.writeLong(status.remaining());
            out.writeInt(status.stages().size());
            for(var stage:status.stages()){
                out.writeUTF(stage.owner().name());out.writeUTF(stage.binding().name());out.writeLong(stage.sequence());
                out.writeUTF(stage.code());uuid(out,stage.evidence());uuid(out,stage.predecessor());uuid(out,stage.output());
                out.writeInt(stage.version());out.writeLong(stage.ticks());out.writeBoolean(stage.previewOnly());
            }
            out.writeBoolean(status.terminal().isPresent());
            if(status.terminal().isPresent()){
                var end=status.terminal().get();
                out.writeUTF(end.shell().name());out.writeUTF(end.reason().name());
                if(extended){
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
    private static byte[] sealed(Path path)throws Exception{return sealed(path,MAX_BYTES);}
    private static byte[] sealed(Path path,int limit)throws Exception{
        if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)||Files.size(path)>limit)throw new IOException();
        byte[] all=Files.readAllBytes(path);
        if(all.length<=32)throw new IOException();
        byte[] payload=Arrays.copyOf(all,all.length-32);
        if(!MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(payload),
            Arrays.copyOfRange(all,payload.length,all.length)))throw new IOException();
        return payload;
    }
    private static void validate(Snapshot row)throws IOException{
        var status=row.status();
        if(status.stages().size()>7 || status.remaining()<0 || status.remaining()>400 ||
                row.epoch()<0 || row.generation()<1)throw new IOException();
        var previous=status.trace();
        Set<UUID> outputs=new HashSet<>();
        outputs.add(previous);
        var binding=row.scope().mode()==Mode.SIMULATION?Binding.SIMULATED:Binding.UNAVAILABLE;
        int sequence=0;
        for(var step:status.stages()){
            if(step.sequence()!=++sequence || step.version()!=1 || step.binding()!=binding ||
                    !previous.equals(step.predecessor()) || !outputs.add(step.output()))throw new IOException();
            previous=step.output();
        }
        if(status.terminal().isEmpty())return;
        var end=status.terminal().get();
        var effects=end.effects();
        if(end.shell()==Shell.REAL_COMPLETE || effects.confirmed()<0 || effects.remaining()<0 ||
                effects.receipts().size()>MAX_BYTES/16 ||
                new HashSet<>(effects.receipts()).size()!=effects.receipts().size() ||
                (end.last().isPresent() || !effects.equals(Lifecycle.NONE)) && status.stages().isEmpty() ||
                effects.certainty()==Certainty.UNCERTAIN && (end.shell()!=Shell.INTERRUPTED ||
                    end.reason()!=Reason.INTERRUPTED || end.last().isPresent()))throw new IOException();
    }
    private static Snapshot decode(Path path)throws Exception{
        try(var in=new DataInputStream(new ByteArrayInputStream(sealed(path)))){
            int version=in.readInt();
            if(version!=1 && version!=2)throw new UnsupportedOperationException();
            var scope=new Scope(uuid(in),uuid(in),uuid(in),Mode.valueOf(in.readUTF()));
            long epoch=in.readLong(), generation=in.readLong(),revision=in.readLong();
            var id=uuid(in);var trace=uuid(in);long left=in.readLong();
            if(!path.getFileName().toString().equals(id+".run"))throw new IOException();
            int count=in.readInt();
            if(count<0 || count>7)throw new IOException();
            var stages=new ArrayList<Stage>();
            for(int i=0;i<count;i++)stages.add(new Stage(Component.valueOf(in.readUTF()),Binding.valueOf(in.readUTF()),
                in.readLong(),in.readUTF(),uuid(in),uuid(in),uuid(in),in.readInt(),in.readLong(),in.readBoolean()));
            var terminal=in.readBoolean()?Lifecycle.end(Shell.valueOf(in.readUTF()),Reason.valueOf(in.readUTF()),stages):null;
            if(version==2){
                if(terminal==null || stages.isEmpty())throw new IOException();
                String family=in.readUTF(),name=in.readUTF();
                Outcome last=switch(family){
                    case "" -> null;
                    case "Route" -> Route.valueOf(name);
                    case "ResearchEnd" -> ResearchEnd.valueOf(name);
                    case "End" -> End.valueOf(name);
                    default -> throw new IOException("unknown outcome");
                };
                var certainty=Certainty.valueOf(in.readUTF());
                int confirmed=in.readInt(),remaining=in.readInt(),n=in.readInt();
                if(n<0 || n>in.available()/16 || confirmed<0 || remaining<0)throw new IOException();
                List<UUID> receipts=new ArrayList<>();
                for(int i=0;i<n;i++)receipts.add(uuid(in));
                terminal=new Terminal(terminal.shell(),Optional.ofNullable(last),terminal.reason(),
                    terminal.owner(),terminal.binding(),new Effects(certainty,confirmed,remaining,receipts));
            }
            if(in.available()!=0 || revision!=(terminal==null?1:2))throw new IOException();
            var row=new Snapshot(scope,epoch,generation,revision,Lifecycle.transition(id,trace,
                terminal==null?Phase.ACTIVE:Phase.CLOSED,stages,left,terminal));
            validate(row);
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
    private LinkedHashSet<UUID> retained()throws Exception{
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
        var buf=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(buf)){
            out.writeInt(1);
            for(var id:ids)uuid(out,id);
        }
        replace(root.resolve("retained"),buf.toByteArray());
    }
    private List<Path> inventory()throws Exception{
        var files=new TreeSet<Path>();
        try(var stream=Files.list(root)){
            stream.filter(FileStore::runFile).limit(MAX_RUNS+1).forEach(files::add);
        }
        if(files.size()>MAX_RUNS)return new ArrayList<>(files);
        var ordered=new ArrayList<Path>();
        for(var id:retained()){
            var path=root.resolve(id+".run");
            if(!files.remove(path))throw new IOException("missing retained run");
            ordered.add(path);
        }
        ordered.addAll(0,files);
        return ordered;
    }
    private ReadResult page(Optional<Scope> scope,long offset,int limit)throws IOException{
        Cursor cursor=offset==0?new Cursor(scope,0):cursors.remove(offset);
        if(cursor==null || !cursor.scope().equals(scope))
            return failed(ReadState.CONFLICT,Reason.STALE_OBSERVATION);
        if(offset==0 || page==null){
            try{page=inventory();}
            catch(FileSystemException error){throw error;}
            catch(Exception invalid){return failed(ReadState.CORRUPT,Reason.ARTIFACT_INVALID);}
        }
        if(page.size()>MAX_RUNS)return failed(ReadState.UNAVAILABLE,Reason.STORAGE_LIMIT_REACHED);
        int index=cursor.offset();
        List<Snapshot> rows=new ArrayList<>();
        for(int i=0;i<limit && index<page.size();i++){
            try{
                var snap=decode(page.get(index++));
                if(scope.isEmpty()||scope.get().equals(snap.scope()))rows.add(snap);
            }catch(UnsupportedOperationException e){
                return failed(ReadState.UNSUPPORTED_VERSION,Reason.ARTIFACT_INCOMPATIBLE);
            }catch(FileSystemException e){
                return failed(ReadState.UNAVAILABLE,Reason.STORAGE_UNAVAILABLE);
            }catch(Exception e){
                return failed(ReadState.CORRUPT,Reason.ARTIFACT_INVALID);
            }
        }
        long next=-1;
        if(index<page.size()){
            if(cursors.size()>=64)cursors.remove(cursors.keySet().iterator().next());
            next=++nextCursor;
            cursors.put(next,new Cursor(scope,index));
        }
        ReadState result=rows.isEmpty() && next<0 && offset==0?ReadState.MISSING:ReadState.FOUND;
        return new ReadResult(rows,next,Optional.empty(),generation,result);
    }
    public synchronized CompletionStage<ReadResult> read(Optional<Scope> scope,long offset,int limit){
        pending=null;
        return worker.enqueue(()->{
            if(limit<1||limit>64||offset<0)return failed(ReadState.CONFLICT,Reason.REQUEST_INVALID);
            try{
                Files.createDirectories(root);
                try(var channel=FileChannel.open(root.resolve(".lock"),CREATE,READ,WRITE,LinkOption.NOFOLLOW_LINKS);
                        var lock=channel.lock()){
                    long current=revision(channel);
                    if(generation!=current){
                        generation=current;
                        cursors.clear();
                        page=null;
                    }
                    return page(scope,offset,limit);
                }
            }catch(java.nio.channels.OverlappingFileLockException busy){
                return failed(ReadState.CONFLICT,Reason.STALE_OBSERVATION);
            }catch(IOException error){
                return failed(ReadState.UNAVAILABLE,Reason.STORAGE_UNAVAILABLE);
            }
        });
    }
    private static Ack ack(Snapshot s,long expected,WriteState state){
        return new Ack(s.status().run(),s.scope(),s.epoch(),s.generation(),s.revision(),
            expected,s.revision(),state);
    }
    private void replace(Path target,byte[] data)throws Exception{
        publish(target,data);
        syncDirectory();
    }
    private void syncDirectory()throws IOException{
        try(var dir=FileChannel.open(root,READ)){dir.force(true);}
    }
    private void publish(Path target,byte[] data)throws Exception{
        Path temp=Files.createTempFile(root,"pending-",".tmp");
        try{
            var bytes=ByteBuffer.allocate(data.length+32).put(data)
                .put(MessageDigest.getInstance("SHA-256").digest(data)).flip();
            try(var channel=FileChannel.open(temp,WRITE)){
                while(bytes.hasRemaining())channel.write(bytes);
                channel.force(true);
            }
            Files.move(temp,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        }finally{Files.deleteIfExists(temp);}
    }
    private static void invalidate(FileChannel channel)throws IOException{
        var bytes=ByteBuffer.allocate(Long.BYTES).putLong(Math.incrementExact(revision(channel))).flip();
        channel.position(0);
        while(bytes.hasRemaining())channel.write(bytes);
        channel.force(true);
    }
    private static boolean closed(Path run){
        try{
            var status=decode(run).status();
            return status.terminal().isPresent() && Lifecycle.visible(status).phase()==Phase.CLOSED;
        }
        catch(Exception unreadable){return false;}
    }
    /**
     * The retention rule: a world and mode keep at most MAX_RUNS run files. A new run that finds the store full
     * expires the oldest closed runs by last write, EXPIRY at a time. Unresolved and unreadable rows never expire.
     */
    private boolean room(FileChannel channel,Set<UUID> retained)throws Exception{
        List<Path> runs;
        try(var stream=Files.list(root)){runs=stream.filter(FileStore::runFile).limit(MAX_RUNS+1).toList();}
        if(runs.size()<MAX_RUNS)return true;
        if(runs.size()>MAX_RUNS)return false;
        Map<Path,FileTime> written=new HashMap<>();
        for(var run:runs)written.put(run,Files.getLastModifiedTime(run,LinkOption.NOFOLLOW_LINKS));
        var oldest=new ArrayList<>(runs);
        oldest.sort(Comparator.comparing((Path run)->written.get(run)).thenComparing(Comparator.naturalOrder()));
        List<Path> expired=new ArrayList<>();
        for(var run:oldest){
            if(expired.size()==EXPIRY)break;
            if(closed(run))expired.add(run);
        }
        if(expired.isEmpty())return false;
        invalidate(channel);
        // Remove expiry obligations before deletion. A cut can leave an extra closed
        // file to examine on the next pass, never a promised row that we deleted.
        for(var run:expired)retained.remove(UUID.fromString(run.getFileName().toString().substring(0,36)));
        save(retained);
        for(var run:expired)Files.delete(run);
        return true;
    }
    private record Write(Scope scope,Snapshot row,long expected){}
    private final class Batch {
        final List<Write> offers=new ArrayList<>();
        final List<Ack> replies=new ArrayList<>();
        boolean publishing;

        Ack process(int index){
            // Detach on the one file worker. Never hold the submission monitor during I/O.
            if(index==0){
                synchronized(FileStore.this){if(pending==this)pending=null;}
                try{
                    Files.createDirectories(root);
                    try(var channel=FileChannel.open(root.resolve(".lock"),CREATE,READ,WRITE,LinkOption.NOFOLLOW_LINKS);
                            var lock=channel.lock()){
                        var ids=retained();
                        for(var request:offers)replies.add(write(channel,ids,request));
                        if(publishing){
                            // Each snapshot has been forced and atomically renamed. Complete no
                            // acknowledgement until both directory and inventory are durable.
                            syncDirectory();
                            save(ids);
                        }
                    }
                }catch(java.nio.channels.OverlappingFileLockException busy){
                    fail(WriteState.CONFLICT);
                }catch(Exception error){
                    fail(publishing?WriteState.UNCERTAIN:WriteState.FAILED);
                }
            }
            return replies.get(index);
        }
        void fail(WriteState state){
            replies.clear();
            for(var request:offers)replies.add(ack(request.row(),request.expected(),state));
        }
        Ack write(FileChannel channel,LinkedHashSet<UUID> ids,Write request)throws Exception{
            var s=request.row();
            var scope=request.scope();
            long expected=request.expected();
            var id=s.status().run();
            var conflict=ack(s,expected,WriteState.CONFLICT);
            Path target=root.resolve(id+".run");
            if(!scope.equals(s.scope()) || expected+1!=s.revision() ||
                    s.status().terminal().isPresent()!=(expected==1) ||
                    (expected==0?s.status().phase()!=Phase.ACTIVE:expected!=1||s.status().phase()!=Phase.CLOSED))
                return conflict;
            validate(s);
            byte[] data=encode(s);
            if(data.length+32>MAX_BYTES)return ack(s,expected,WriteState.FAILED);
            if(Files.exists(target,LinkOption.NOFOLLOW_LINKS)){
                var old=decode(target);
                if(old.revision()!=expected || !old.scope().equals(scope) || old.status().terminal().isPresent()
                    || old.generation()>s.generation() || old.epoch()>s.epoch()
                    || !old.status().trace().equals(s.status().trace()))return conflict;
            }else{
                if(expected!=0||ids.contains(id))return conflict;
                if(!room(channel,ids))return ack(s,expected,WriteState.FAILED);
            }
            if(!publishing)invalidate(channel);
            publishing=true;
            publish(target,data);
            ids.addLast(id);
            return ack(s,expected,WriteState.COMMITTED);
        }
    }
    private Batch pending;
    /**
     * The world identity kept beside the runs, created on first use, so it survives a moved server directory.
     * It is never created beside stored runs, which would then belong to no world.
     */
    public synchronized CompletionStage<UUID> world(){
        pending=null;
        return worker.enqueue(()->{
            Files.createDirectories(root);
            try(var channel=FileChannel.open(root.resolve(".lock"),CREATE,READ,WRITE,LinkOption.NOFOLLOW_LINKS);
                    var lock=channel.lock()){
                Path file=root.resolve("world");
                if(!Files.exists(file,LinkOption.NOFOLLOW_LINKS)){
                    try(var stream=Files.list(root)){
                        if(Files.exists(root.resolve("retained")) || stream.anyMatch(FileStore::runFile))throw new IOException("world identity missing beside stored runs");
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
                try(var in=new DataInputStream(new ByteArrayInputStream(data))){return uuid(in);}
            }
        });
    }
    public synchronized CompletionStage<Ack> compareAndSet(Scope scope,Snapshot s,long expected){
        // Group only adjacent closures. Each offer still consumes its own worker slot.
        var batch=expected==1 && pending!=null?pending:new Batch();
        int index=batch.offers.size();
        var result=worker.enqueue(()->batch.process(index));
        if(!result.isCompletedExceptionally())batch.offers.add(new Write(scope,s,expected));
        pending=expected==1 && batch.offers.size()<64?batch:null;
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
            flushing=worker.enqueue(()->{out.flush();return null;});
        }
    }
    // An invalid configuration can surface on a late bind during a tick.
    // Queue the finalizer behind any in-flight world() call, without waiting here.
    public synchronized void beginClose(){
        if(closing)return;
        closing=true;
        if(telemetryDirectory!=null){
            drain=worker.enqueue(()->{
                if(export!=null)export.finish();
                return null;
            });
        }
        worker.close();
    }
    public void close(){
        beginClose();
        // The server waits for its last batch only at SERVER_STOPPED.
        if(drain==null)return;
        try{drain.get(5,TimeUnit.SECONDS);}
        catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
        catch(ExecutionException|TimeoutException failure){throw new IllegalStateException("telemetry shutdown failed");}
    }
    private static final class Export implements Telemetry {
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
        public boolean offer(Event event){return !failed && queue.offer(event);}
        public void dropped(){drops++;}

        private static String row(Event event){
            return switch(event){
                case Span s -> String.join("\t","Span",""+s.version(),s.run(),s.trace(),s.span(),s.parent(),
                    s.component().name(),""+s.depth(),s.binding().name(),s.choice(),""+s.ticks(),""+s.millis(),
                    s.outcome(),""+s.simulated(),""+s.previewOnly());
                case Decision d -> String.join("\t","Decision",""+d.version(),d.run(),d.trace(),d.component(),
                    d.point(),String.join(",",d.options()),d.selection(),d.reason(),""+d.ruleVersion(),""+d.simulated());
            };
        }
        private void flush()throws IOException{
            try{
                for(int i=0;i<CAPACITY;i++){
                    var event=queue.poll();
                    if(event==null)break;
                    writer.write(row(event));
                    writer.write('\n');
                }
                writer.flush();
            }catch(IOException e){failed=true;throw e;}
        }
        private void finish()throws IOException{
            try(writer){
                if(failed)throw new IOException();
                flush();
                writer.write("drops\t"+drops+"\n");
            }finally{Arrays.fill(secret,(byte)0);}
        }
    }
}
