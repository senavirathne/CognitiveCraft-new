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
}
