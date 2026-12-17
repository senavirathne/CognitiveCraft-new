package cc;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import cc.fixtures.*;
import static cc.fixtures.FactoryLoader.*;
import java.util.*;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LimitsTest {

    @Test void CT16(){
        var h=new ControlledHost();
        assertThrows(IllegalArgumentException.class,()->open(h,Mode.SIMULATION,21));
        try(var app=open(h,Mode.SIMULATION,20)){
            for(int i=0;i<32;i++){
                var source=h.person();app.connect(source);
                var f=app.submit(source,cmd("request strategy key"));
                assertFalse(f.toCompletableFuture().isDone());
                assertInstanceOf(Rejected.class,app.submit(source,cmd("ask x")).toCompletableFuture().join());
            }
            assertInstanceOf(Rejected.class,app.submit(h.a,cmd("ask y")).toCompletableFuture().join());
        }
    }
}
