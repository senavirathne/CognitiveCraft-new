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
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import static java.nio.file.StandardOpenOption.*;

public final class FileStore implements Storage {
    private final Path root;
    private final StorageWorker worker=new StorageWorker();
    private List<Path> page;
    private long cursor;
    public FileStore(Path root){this.root=root.toAbsolutePath().normalize();}
    private static void uuid(DataOutputStream out,UUID id)throws IOException{
        out.writeLong(id.getMostSignificantBits());out.writeLong(id.getLeastSignificantBits());
    }
    private static UUID uuid(DataInputStream in)throws IOException{return new UUID(in.readLong(),in.readLong());}
    private static byte[] encode(Snapshot s)throws IOException{
        var buf=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(buf)){
            var scope=s.scope();var status=s.status();
            out.writeInt(1);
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
                if(!end.effects().equals(Lifecycle.NONE)||end.last().isPresent())throw new IOException("unsupported outcome");
                out.writeUTF(end.shell().name());out.writeUTF(end.reason().name());
            }
        }
        return buf.toByteArray();
    }
    private static Snapshot decode(Path path)throws Exception{
        if(Files.isSymbolicLink(path)||Files.size(path)>65536)throw new IOException();
        byte[] all=Files.readAllBytes(path);
        if(all.length<=32)throw new IOException();
        byte[] payload=Arrays.copyOf(all,all.length-32);
        if(!MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(payload),
            Arrays.copyOfRange(all,payload.length,all.length)))throw new IOException();
        try(var in=new DataInputStream(new ByteArrayInputStream(payload))){
            if(in.readInt()!=1)throw new UnsupportedOperationException();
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
            if(in.available()!=0 || revision!=(terminal==null?1:2))throw new IOException();
            return new Snapshot(scope,epoch,generation,revision,Lifecycle.transition(id,trace,
                terminal==null?Phase.ACTIVE:Phase.CLOSED,stages,left,terminal));
        }
    }
    private ReadResult failed(Reason r){return new ReadResult(List.of(),-1,Optional.of(r));}
    public CompletionStage<ReadResult> read(Optional<Scope> scope,long offset,int limit){
        return worker.enqueue(()->{
            try{
                if(limit<1||limit>64||offset<0) return failed(Reason.REQUEST_INVALID);
                Files.createDirectories(root);
                if(offset==0){
                    try(var stream=Files.list(root)){
                        page=stream.filter(p->p.toString().endsWith(".run")).sorted().limit(8193).toList();
                    }
                    if(page.size()>8192)return failed(Reason.STORAGE_LIMIT_REACHED);
                    cursor=0;
                }
                if(page==null||cursor!=offset)return failed(Reason.STALE_OBSERVATION);
                List<Snapshot> rows=new ArrayList<>();
                for(int i=0;i<limit&&cursor<page.size();i++){
                    var snap=decode(page.get((int)cursor++));
                    if(scope.isEmpty()||scope.get().equals(snap.scope()))rows.add(snap);
                }
                if(cursor==page.size()){cursor=-1;page=null;}
                return new ReadResult(rows,cursor,Optional.empty());
            }catch(UnsupportedOperationException e){return failed(Reason.ARTIFACT_INCOMPATIBLE);}
            catch(Exception e){return failed(Reason.STORAGE_UNAVAILABLE);}
        });
    }
    public CompletionStage<Ack> compareAndSet(Scope scope,Snapshot s,long expected){
        return worker.enqueue(()->{
            Files.createDirectories(root);
            Path target=root.resolve(s.status().run()+".run");
            var no=new Ack(s.status().run(),scope,s.epoch(),s.generation(),s.revision(),false);
            if(!scope.equals(s.scope()) || expected+1!=s.revision() ||
                    (expected==0?s.status().phase()!=Phase.ACTIVE:expected!=1||s.status().phase()!=Phase.CLOSED))return no;
            try(var lockFile=FileChannel.open(root.resolve(".lock"),CREATE,WRITE);var lock=lockFile.lock()){
                if(Files.exists(target)){
                    var old=decode(target);
                    if(old.revision()!=expected||!old.scope().equals(scope)||old.status().terminal().isPresent()
                        ||!old.status().trace().equals(s.status().trace()))return no;
                }else if(expected!=0)return no;
                Path temp=Files.createTempFile(root,"pending-",".tmp");
                try{
                    var data=encode(s);
                    var buf=ByteBuffer.allocate(data.length+32).put(data).put(MessageDigest.getInstance("SHA-256").digest(data)).flip();
                    try(var channel=FileChannel.open(temp,WRITE)){
                        while(buf.hasRemaining())channel.write(buf);
                        channel.force(true);
                    }
                    Files.move(temp,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
                    try(var dir=FileChannel.open(root,READ)){dir.force(true);}
                    page=null;
                }finally{Files.deleteIfExists(temp);}
            }
            return new Ack(s.status().run(),scope,s.epoch(),s.generation(),s.revision(),true);
        });
    }
    public void close(){worker.close();}
}
