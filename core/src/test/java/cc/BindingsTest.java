package cc;
import cc.contract.Types.*;
import cc.contract.Outcomes.*;
import cc.fixtures.*;
import static cc.fixtures.FactoryLoader.*;
import java.util.*;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BindingsTest {

    @Test void CT08() throws Exception {
        var m=type().getMethod("validate",Mode.class,List.class);
        var entries=new ArrayList<String>();
        for(var c:Component.values())entries.add(c+":UNAVAILABLE");
        m.invoke(null,Mode.PRODUCTION,entries);
        for(String bad:List.of("Domain:SIMULATED","Domain:REAL","Test:UNAVAILABLE","Domain:UNAVAILABLE:SIMULATED")){
            var copy=new ArrayList<>(entries);copy.set(0,bad);
            assertThrows(java.lang.reflect.InvocationTargetException.class,()->m.invoke(null,Mode.PRODUCTION,copy));
        }
        assertThrows(java.lang.reflect.InvocationTargetException.class,()->m.invoke(null,Mode.PRODUCTION,List.of()));
    }
    @Test void CT09() throws Exception {
        for(Component c:Component.values())for(String kind:List.of("Simulated","Unavailable")){
            String pkg="cc."+c.name().toLowerCase()+".";
            var impl=Class.forName(pkg+kind);
            assertTrue(Class.forName(pkg+c).isAssignableFrom(impl));
            assertNotNull(impl.getConstructor().newInstance());
        }
    }
}
