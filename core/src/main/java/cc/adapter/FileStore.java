package cc.adapter;

import cc.contract.Ports.Storage;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import cc.platform.Lifecycle;
import cc.platform.StorageWorker;
import java.io.*;
import java.nio.*;
import java.nio.channels.FileChannel;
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
    public FileStore(Path root){this.root=root.toAbsolutePath().normalize();}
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
    private static byte[] sealed(Path path)throws Exception{
        if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)||Files.size(path)>MAX_BYTES)throw new IOException();
        byte[] all=Files.readAllBytes(path);
        if(all.length<=32)throw new IOException();
        byte[] payload=Arrays.copyOf(all,all.length-32);
        if(!MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(payload),
            Arrays.copyOfRange(all,payload.length,all.length)))throw new IOException();
        return payload;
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
            return new Snapshot(scope,epoch,generation,revision,Lifecycle.transition(id,trace,
                terminal==null?Phase.ACTIVE:Phase.CLOSED,stages,left,terminal));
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
    private ReadResult page(Optional<Scope> scope,long offset,int limit)throws IOException{
        Cursor cursor=offset==0?new Cursor(scope,0):cursors.remove(offset);
        if(cursor==null || !cursor.scope().equals(scope))
            return failed(ReadState.CONFLICT,Reason.STALE_OBSERVATION);
        if(offset==0 || page==null){
            try(var stream=Files.list(root)){
                page=stream.filter(FileStore::runFile).limit(MAX_RUNS+1).sorted().toList();
            }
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
    public CompletionStage<ReadResult> read(Optional<Scope> scope,long offset,int limit){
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
        Path temp=Files.createTempFile(root,"pending-",".tmp");
        try{
            var bytes=ByteBuffer.allocate(data.length+32).put(data)
                .put(MessageDigest.getInstance("SHA-256").digest(data)).flip();
            try(var channel=FileChannel.open(temp,WRITE)){
                while(bytes.hasRemaining())channel.write(bytes);
                channel.force(true);
            }
            Files.move(temp,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            try(var dir=FileChannel.open(root,READ)){dir.force(true);}
        }finally{Files.deleteIfExists(temp);}
    }
    private static void invalidate(FileChannel channel)throws IOException{
        var bytes=ByteBuffer.allocate(Long.BYTES).putLong(Math.incrementExact(revision(channel))).flip();
        channel.position(0);
        while(bytes.hasRemaining())channel.write(bytes);
        channel.force(true);
    }
    private static boolean closed(Path run){
        try{return decode(run).status().terminal().isPresent();}
        catch(Exception unreadable){return false;}
    }
    /**
     * The retention rule: a world and mode keep at most MAX_RUNS run files. A new run that finds the store full
     * expires the oldest closed runs by last write, EXPIRY at a time. Unresolved and unreadable rows never expire.
     */
    private boolean room(FileChannel channel)throws IOException{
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
        for(var run:expired)Files.delete(run);
        return true;
    }
    private Ack write(Scope scope,Snapshot s,long expected){
        var conflict=ack(s,expected,WriteState.CONFLICT);
        Path target=root.resolve(s.status().run()+".run");
        if(!scope.equals(s.scope()) || expected+1!=s.revision() ||
                (expected==0?s.status().phase()!=Phase.ACTIVE:expected!=1||s.status().phase()!=Phase.CLOSED))
            return conflict;
        boolean publishing=false;
        try{
            Files.createDirectories(root);
            try(var channel=FileChannel.open(root.resolve(".lock"),CREATE,READ,WRITE,LinkOption.NOFOLLOW_LINKS);
                    var lock=channel.lock()){
                if(Files.exists(target,LinkOption.NOFOLLOW_LINKS)){
                    var old=decode(target);
                    if(old.revision()!=expected || !old.scope().equals(scope) || old.status().terminal().isPresent()
                        || old.generation()>s.generation() || old.epoch()>s.epoch()
                        || !old.status().trace().equals(s.status().trace()))return conflict;
                }else{
                    if(expected!=0)return conflict;
                    if(!room(channel))return ack(s,expected,WriteState.FAILED);
                }
                if(s.status().terminal().isPresent()){
                    var end=s.status().terminal().get();
                    if(end.shell()==Shell.REAL_COMPLETE || end.effects().certainty()==Certainty.UNCERTAIN ||
                            end.effects().confirmed()<0 || end.effects().remaining()<0 ||
                            end.effects().receipts().size()>MAX_BYTES/16 ||
                            (end.last().isPresent() || !end.effects().equals(Lifecycle.NONE)) && s.status().stages().isEmpty())
                        return ack(s,expected,WriteState.FAILED);
                }
                byte[] data=encode(s);
                if(data.length+32>MAX_BYTES || s.status().stages().size()>7
                        || s.status().terminal().isPresent()!=(expected==1))
                    return ack(s,expected,WriteState.FAILED);
                // Invalidate readers before publication, including those running in another JVM.
                invalidate(channel);
                publishing=true;
                replace(target,data);
                return ack(s,expected,WriteState.COMMITTED);
            }
        }catch(java.nio.channels.OverlappingFileLockException busy){
            return conflict;
        }catch(Exception error){
            return ack(s,expected,publishing?WriteState.UNCERTAIN:WriteState.FAILED);
        }
    }
    /**
     * The world identity kept beside the runs, created on first use, so it survives a moved server directory.
     * It is never created beside stored runs, which would then belong to no world.
     */
    public CompletionStage<UUID> world(){
        return worker.enqueue(()->{
            Files.createDirectories(root);
            try(var channel=FileChannel.open(root.resolve(".lock"),CREATE,READ,WRITE,LinkOption.NOFOLLOW_LINKS);
                    var lock=channel.lock()){
                Path file=root.resolve("world");
                if(!Files.exists(file,LinkOption.NOFOLLOW_LINKS)){
                    try(var stream=Files.list(root)){
                        if(stream.anyMatch(FileStore::runFile))throw new IOException("world identity missing beside stored runs");
                    }
                    var created=new ByteArrayOutputStream();
                    try(var out=new DataOutputStream(created)){uuid(out,UUID.randomUUID());}
                    replace(file,created.toByteArray());
                }
                byte[] data=sealed(file);
                if(data.length!=16)throw new IOException("invalid world identity");
                try(var in=new DataInputStream(new ByteArrayInputStream(data))){return uuid(in);}
            }
        });
    }
    public CompletionStage<Ack> compareAndSet(Scope scope,Snapshot s,long expected){
        return worker.enqueue(()->write(scope,s,expected));
    }
    public void close(){worker.close();}
}
