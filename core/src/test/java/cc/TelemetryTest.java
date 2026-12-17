package cc;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import cc.fixtures.*;
import static cc.fixtures.FactoryLoader.*;
import java.util.*;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TelemetryTest {

    @Test void CT11(){
        var h=new ControlledHost();
        String canary=UUID.randomUUID().toString();
        try(var app=open(h,Mode.PRODUCTION,1)){
            finish(app,h.a,submit(app,h.a,"ask "+canary));
            assertFalse(h.disk.toString().contains(canary));
            assertFalse(h.messages.toString().contains(canary));
        }
    }
}
