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
}
