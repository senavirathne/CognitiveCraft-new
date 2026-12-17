package cc;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
public final class ShellGameTests {
    @GameTest
    public void registered(GameTestHelper h) {
        var node=h.getLevel().getServer().getCommands().getDispatcher().getRoot().getChild("cc");
        h.assertTrue(node!=null && !node.getChildren().isEmpty(),"absent player channel");
        h.succeed();
    }
}
