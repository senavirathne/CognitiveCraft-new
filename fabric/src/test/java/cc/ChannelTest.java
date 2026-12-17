package cc;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;
import java.nio.file.*;
public class ChannelTest {
    @Test void CT15() throws Exception {
        for(String file:new String[]{"ci/limits.py","ci/verify.py","config/telemetry.json","e2e/client/ClientDriver.java"})
            assertTrue(Files.isRegularFile(Path.of(file)));
        assertTrue(cc.contract.Ports.Player.class.isAssignableFrom(Class.forName("cc.FabricPlayer")));
    }
}
