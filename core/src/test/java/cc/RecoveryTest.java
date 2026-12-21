package cc;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import cc.fixtures.*;
import static cc.fixtures.FactoryLoader.*;
import java.util.*;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RecoveryTest {

    @Test void CT06(){
        var h=new ControlledHost();
        var a=open(h,Mode.SIMULATION,1);
        var closed=submit(a,h.a,"request history x");
        var before=finish(a,h.a,closed);
        var live=submit(a,h.b,"ask hi");
        a.close();
        try(var app=open(h,Mode.SIMULATION,1)){
            assertEquals(before,app.status(h.a,closed));
            assertEquals(Shell.INTERRUPTED,app.status(h.b,live).terminal().orElseThrow().shell());
            assertTrue(app.suggest(h.b,true).isEmpty());
        }
    }
    @Test void CT06Files(@org.junit.jupiter.api.io.TempDir Path folder) throws Exception {
        var host=new ControlledHost();
        var app=open(host,Mode.SIMULATION,1);
        var id=submit(app,host.a,"request work a");
        var first=host.disk.get(id);
        finish(app,host.a,id);
        var end=host.disk.get(id);
        try(var disk=files(folder)){
            assertTrue(disk.compareAndSet(first.scope(),first,0).toCompletableFuture().get().committed());
            assertFalse(disk.compareAndSet(first.scope(),first,0).toCompletableFuture().get().committed());
            assertTrue(disk.compareAndSet(first.scope(),end,1).toCompletableFuture().get().committed());
        }
        try(var disk=files(folder)){
            var rows=disk.read(Optional.of(first.scope()),0,64).toCompletableFuture().get();
            assertEquals(List.of(end),rows.rows());
        }
        app.close();
    }
    @Test void CT06WriteStates(){
        for(var state:List.of(WriteState.UNCERTAIN,WriteState.FAILED)){
            var h=new ControlledHost();
            try(var app=open(h,Mode.SIMULATION,1)){
                var id=submit(app,h.a,"citizens");
                h.fail=state==WriteState.FAILED;
                h.pause=true;
                app.tick();
                var a=h.ack;
                h.pending.complete(new Ack(id,a.scope(),a.epoch(),a.generation(),a.revision(),1,2,state));
                app.tick();
                if(h.fail){
                    assertEquals(Phase.FENCED,app.status(h.a,id).phase());
                    assertTrue(h.messages.stream().noneMatch(m->m.contains("done")));
                }else{
                    assertEquals(Phase.RECONCILING,app.status(h.a,id).phase());
                    assertEquals(h.disk.get(id).status(),finish(app,h.a,id));
                }
            }
        }
    }
    @Test void CT06LostTerminalAck(){
        var h=new ControlledHost();
        try(var app=open(h,Mode.SIMULATION,1)){
            var id=submit(app,h.a,"citizens");
            h.pause=true;
            app.tick();
            assertEquals(Phase.CLOSING,app.status(h.a,id).phase());
            assertTrue(h.messages.stream().noneMatch(s->s.contains("done")));
            h.pending.completeExceptionally(new java.io.IOException("lost ack"));
            app.tick();
            assertEquals(Phase.RECONCILING,app.status(h.a,id).phase());
            assertEquals(h.disk.get(id).status(),finish(app,h.a,id));
            assertEquals(1,h.messages.stream().filter(s->s.contains("done")).count());
        }
    }

    @Test void CT06Corruption(@org.junit.jupiter.api.io.TempDir Path folder) throws Exception {
        var h=new ControlledHost();
        try(var app=open(h,Mode.SIMULATION,1);var disk=files(folder)){
            assertEquals(ReadState.MISSING,disk.read(Optional.empty(),0,64).toCompletableFuture().get().state());
            var id=submit(app,h.a,"citizens");
            var row=h.disk.get(id);
            assertTrue(disk.compareAndSet(row.scope(),row,0).toCompletableFuture().get().committed());
            var path=folder.resolve(id+".run");
            byte[] original=Files.readAllBytes(path);
            byte[] changed=original.clone();
            changed[5]^=1;
            Files.write(path,changed);
            var corrupt=disk.read(Optional.empty(),0,64).toCompletableFuture().get();
            assertEquals(ReadState.CORRUPT,corrupt.state());
            assertTrue(corrupt.failure().isPresent());
            assertArrayEquals(changed,Files.readAllBytes(path));
            original[3]=99;
            var hash=java.security.MessageDigest.getInstance("SHA-256").digest(Arrays.copyOf(original,original.length-32));
            System.arraycopy(hash,0,original,original.length-32,32);
            Files.write(path,original);
            var incompatible=disk.read(Optional.empty(),0,64).toCompletableFuture().get();
            assertEquals(ReadState.UNSUPPORTED_VERSION,incompatible.state());
            assertArrayEquals(original,Files.readAllBytes(path));
        }
    }
    @Test void CT06CursorAndProcess(@org.junit.jupiter.api.io.TempDir Path folder) throws Exception {
        var h=new ControlledHost();
        try(var app=open(h,Mode.SIMULATION,1);var disk=files(folder);var concurrent=files(folder)){
            var id=submit(app,h.a,"citizens");
            var row=h.disk.get(id);
            var left=disk.compareAndSet(row.scope(),row,0);
            var right=concurrent.compareAndSet(row.scope(),row,0);
            var states=List.of(left.toCompletableFuture().get().state(),right.toCompletableFuture().get().state());
            assertEquals(1,Collections.frequency(states,WriteState.COMMITTED));
            assertEquals(1,Collections.frequency(states,WriteState.CONFLICT));
            var other=h.disk.get(submit(app,h.b,"citizens"));
            assertTrue(disk.compareAndSet(other.scope(),other,0).toCompletableFuture().get().committed());
            var page=disk.read(Optional.empty(),0,1).toCompletableFuture().get();
            assertTrue(page.cursor()>0);
            finish(app,h.a,id);
            assertTrue(concurrent.compareAndSet(row.scope(),h.disk.get(id),1).toCompletableFuture().get().committed());
            assertEquals(ReadState.CONFLICT,disk.read(Optional.empty(),page.cursor(),1).toCompletableFuture().get().state());
        }
        String cp=String.join(java.io.File.pathSeparator,Arrays.stream(new Class<?>[]{
            RecoveryTest.class,App.class,type(),org.junit.jupiter.api.Test.class
        }).map(c->c.getProtectionDomain().getCodeSource().getLocation().getPath()).toList());
        var process=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
            "-cp",cp,RecoveryTest.class.getName(),folder.toString()).inheritIO().start();
        try{
            assertTrue(process.waitFor(15,java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(0,process.exitValue());
        }finally{process.destroyForcibly();}
    }
    public static void main(String[] args)throws Exception {
        try(var store=files(Path.of(args[0]))){
            var rows=store.read(Optional.empty(),0,64).toCompletableFuture().get().rows();
            if(rows.size()!=2 || rows.stream().filter(r->r.revision()==2 && r.status().terminal().isPresent()).count()!=1)
                throw new AssertionError("second JVM could not reopen committed data");
        }
    }

    // The start succeeds. Only terminal publication and the subsequent read can be interrupted.
    private static class Cut implements cc.contract.Ports.Storage {
        final cc.contract.Ports.Storage store;
        boolean outage, refuse;
        int starts, finals;
        Cut(cc.contract.Ports.Storage store) { this.store=store; }
        public java.util.concurrent.CompletionStage<ReadResult> read(Optional<Scope> scope,long cursor,int limit) {
            if (outage && scope.isPresent()) return java.util.concurrent.CompletableFuture.completedFuture(
                new ReadResult(List.of(),-1,Optional.of(Reason.STORAGE_UNAVAILABLE)));
            return store.read(scope,cursor,limit);
        }
        public java.util.concurrent.CompletionStage<Ack> compareAndSet(Scope scope,Snapshot row,long expected) {
            if (expected==0) {
                starts++;
                return store.compareAndSet(scope,row,expected);
            }
            finals++;
            if (refuse) return java.util.concurrent.CompletableFuture.completedFuture(
                new Ack(row.status().run(),scope,row.epoch(),row.generation(),row.revision(),
                    expected,row.revision(),WriteState.FAILED));
            return store.compareAndSet(scope,row,expected).thenApply(ack -> {
                if (!ack.committed()) throw new AssertionError("terminal must reach the journal");
                throw new java.util.concurrent.CompletionException(new java.io.IOException("lost reply"));
            });
        }
        public void close() { store.close(); }
    }

    @Test void CT06AllOwnersRecover() {
        for (Mode mode:Mode.values()) {
            var h=new ControlledHost();
            var disk=new Cut(h);
            disk.outage=true;
            try (var app=open(h,mode,1,disk)) {
                var keys=new LinkedHashMap<PrincipalSource,UUID>();
                for (int batch=0;batch<2;batch++) {
                    var pending=new LinkedHashMap<PrincipalSource,java.util.concurrent.CompletableFuture<Submission>>();
                    for (int i=0;i<32;i++) {
                        var p=h.person();
                        app.connect(p);
                        pending.put(p,app.submit(p,cmd("citizens")).toCompletableFuture());
                    }
                    app.tick();
                    pending.forEach((p,f) -> keys.put(p,assertInstanceOf(Accepted.class,f.getNow(null)).run()));
                    for (int i=0;i<402;i++) app.tick();
                }
                assertEquals(64,h.disk.size());
                for (var id:keys.values()) assertEquals(Phase.CLOSED,h.disk.get(id).status().phase());
                keys.forEach((p,id) -> assertEquals(Phase.FENCED,app.status(p,id).phase()));
                assertTrue(h.messages.stream().noneMatch(m -> m.contains("done") || m.contains("not available yet")));
                disk.outage=false;
                for (int i=0;i<1000;i++) app.tick();
                keys.forEach((p,id) -> {
                    var stored=h.disk.get(id).status();
                    assertEquals(stored,app.status(p,id),"lost terminal after readable storage");
                    assertEquals(1,Collections.frequency(h.messages,p.principal()+" "+stored.message()));
                    assertEquals("run unavailable",app.status(h.b,id).message());
                });
                assertEquals(64,disk.starts);
                assertEquals(64,disk.finals);
                assertTrue(app.ready());
                assertDoesNotThrow(() -> submit(app,h.a,"citizens"));
            }
        }
    }

    @Test void CT06ReserveHistoryBeforeWrite() {
        for (int ticks:List.of(0,1,2,3)) {
            var h=new ControlledHost();
            var disk=new Cut(h);
            disk.refuse=true;
            try (var app=open(h,Mode.SIMULATION,1,disk)) {
                var prior=new ArrayList<UUID>();
                for (int i=0;i<62;i++) {
                    var id=submit(app,h.a,"citizens");
                    app.tick();
                    app.tick();
                    assertEquals(Phase.FENCED,app.status(h.a,id).phase());
                    prior.add(id);
                }
                var first=app.submit(h.a,cmd("citizens")).toCompletableFuture();
                var second=app.submit(h.b,cmd("citizens")).toCompletableFuture();
                for (int i=0;i<ticks;i++) app.tick();
                var extra=h.person();
                app.connect(extra);
                var denied=app.submit(extra,cmd("citizens")).toCompletableFuture();
                assertEquals(new Rejected(Reason.STORAGE_LIMIT_REACHED),denied.getNow(null),
                    "excess request at tick "+ticks);
                for (int i=0;i<3;i++) app.tick();
                assertEquals(64,disk.starts);
                assertEquals(64,disk.finals);
                assertEquals(64,h.disk.size());
                for (var id:prior) assertEquals(id,app.status(h.a,id).run());
                assertEquals(Phase.FENCED,app.status(h.a,assertInstanceOf(Accepted.class,first.getNow(null)).run()).phase());
                assertEquals(Phase.FENCED,app.status(h.b,assertInstanceOf(Accepted.class,second.getNow(null)).run()).phase());
            }
        }
    }

    @Test void CT06PublicationAcrossProcesses(@org.junit.jupiter.api.io.TempDir Path folder) throws Exception {
        String cp=String.join(java.io.File.pathSeparator,Arrays.stream(new Class<?>[]{
            RecoveryTest.class,App.class,type(),org.junit.jupiter.api.Test.class
        }).map(c->Path.of(java.net.URI.create(c.getProtectionDomain().getCodeSource().getLocation().toString()))
                .toString()).toList());
        for (boolean refused:List.of(true,false)) {
            Path base=Files.createDirectory(folder.resolve(refused?"before":"after"));
            var h=new ControlledHost();
            var disk=new Cut(files(base));
            disk.refuse=refused;
            // A separate barrier waits off the application tick for operations queued on the file worker.
            disk.read(Optional.empty(),0,64).toCompletableFuture().get(10,java.util.concurrent.TimeUnit.SECONDS);
            try (var app=open(h,Mode.SIMULATION,1,disk)) {
                for (int i=0;i<100 && !app.ready();i++) {
                    disk.read(Optional.empty(),0,64).toCompletableFuture().get(10,java.util.concurrent.TimeUnit.SECONDS);
                    app.tick();
                }
                assertTrue(app.ready());
                var pending=app.submit(h.a,cmd("citizens")).toCompletableFuture();
                disk.read(Optional.empty(),0,64).toCompletableFuture().get(10,java.util.concurrent.TimeUnit.SECONDS);
                app.tick();
                var id=assertInstanceOf(Accepted.class,pending.getNow(null)).run();
                app.tick();
                assertEquals(Phase.CLOSING,app.status(h.a,id).phase());
                assertTrue(h.messages.stream().noneMatch(m -> m.contains("done")));
                for (int i=0;i<5;i++) {
                    disk.read(Optional.empty(),0,64).toCompletableFuture().get(10,java.util.concurrent.TimeUnit.SECONDS);
                    app.tick();
                }
                var status=app.status(h.a,id);
                assertEquals(refused?Phase.FENCED:Phase.CLOSED,status.phase());
                assertEquals(refused?0:1,h.messages.stream().filter(m -> m.contains("done")).count());
                assertEquals(1,disk.starts);
                assertEquals(1,disk.finals);
                Files.writeString(base.resolve("expected.txt"),id+" "+status.trace());
            }
            var proc=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-cp",cp,Reopen.class.getName(),base.toString(),Boolean.toString(refused)).inheritIO().start();
            try {
                assertTrue(proc.waitFor(20,java.util.concurrent.TimeUnit.SECONDS));
                assertEquals(0,proc.exitValue());
            } finally { proc.destroyForcibly(); }
        }
    }

    public static class Reopen {
        public static void main(String[] args) throws Exception {
            var path=Path.of(args[0]);
            boolean refused=Boolean.parseBoolean(args[1]);
            try (var store=files(path)) {
                var rows=store.read(Optional.empty(),0,64).toCompletableFuture().get().rows();
                if (rows.size()!=1) throw new AssertionError("wrong durable cardinality");
                var snap=rows.getFirst();
                var s=snap.status();
                if (!Files.readString(path.resolve("expected.txt")).equals(s.run()+" "+s.trace()))
                    throw new AssertionError("journal identity");
                if (refused) {
                    if (snap.revision()!=1 || s.phase()!=Phase.ACTIVE || s.terminal().isPresent())
                        throw new AssertionError("terminal before commit");
                } else if (snap.revision()!=2 || s.phase()!=Phase.CLOSED ||
                        s.terminal().orElseThrow().shell()!=Shell.PREVIEW_COMPLETE)
                    throw new AssertionError("lost committed terminal");
            }
        }
    }

    @Test void CT06RejectedStartKeepsHistory() {
        var h=new ControlledHost();
        try (var app=open(h,Mode.SIMULATION,1)) {
            var closed=new LinkedHashMap<UUID,Status>();
            for (int i=0;i<64;i++) {
                var id=submit(app,h.a,"citizens");
                closed.put(id,finish(app,h.a,id));
            }
            h.fail=true;
            var pending=app.submit(h.b,cmd("catalog")).toCompletableFuture();
            app.tick();
            assertInstanceOf(Rejected.class,pending.getNow(null));
            closed.forEach((id,s) -> assertEquals(s,app.status(h.a,id)));
            h.fail=false;
            var newest=submit(app,h.a,"citizens");
            assertEquals(Shell.PREVIEW_COMPLETE,finish(app,h.a,newest).terminal().orElseThrow().shell());
            assertEquals("run unavailable",app.status(h.a,closed.firstEntry().getKey()).message());
            assertEquals(65,h.disk.size());
        }
    }
}
