package cc;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;
import java.nio.file.*;

public class ChannelTest {
    private static void contains(String path,String... tokens) throws Exception {
        var source=Files.readString(Path.of(path));
        for(var token:tokens)assertTrue(source.contains(token),path+" missing "+token);
    }
    @Test void CT12() throws Exception {
        contains("ci/limits.py","def paths(","def source(","def check(");
        contains("ci/boundaries.json","contracts","implementation");
    }
    @Test void CT13() throws Exception {
        contains("ci/verify.py","def inspect(","def rehearse(","def unpack(");
        contains(".github/workflows/verdict.yml","workflow_run","ci/verify.py");
    }
    @Test void CT14() throws Exception {
        contains(".github/workflows/fast.yml","records-shape","unittest discover");
        assertTrue(Files.isRegularFile(Path.of("config/telemetry.json")));
    }
    @Test void CT15() throws Exception {
        contains("e2e/oracle.py","def compare(","def private(");
        contains("e2e/run.py","--seed","--native");
        contains("e2e/client/ClientDriver.java","ClientDriver");
        assertTrue(cc.contract.Ports.Player.class.isAssignableFrom(Class.forName("cc.FabricPlayer")));
    }
}
