package cc.client;

import java.nio.file.*;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;

public final class ClientDriver implements ClientModInitializer {
    private final Path box=Path.of(System.getenv("CC_BOX"));
    private boolean connected,connecting;
    private String prior="";
    private synchronized void event(String text) {
        try {
            Files.writeString(box.resolve("output"),text.replace('\n',' ')+"\n",
                              StandardOpenOption.CREATE,StandardOpenOption.APPEND);
        } catch (Exception ex) { throw new IllegalStateException(ex); }
    }
    public void onInitializeClient() {
        ClientReceiveMessageEvents.GAME.register((message,overlay)->event(message.getString()));
        ClientReceiveMessageEvents.CHAT.register((message,signed,sender,params,time)->event(message.getString()));
        ClientTickEvents.END_CLIENT_TICK.register(mc->{
            if(!connecting && mc.gui.screen() instanceof TitleScreen) {
                connecting=true;
                String address=System.getenv("CC_ADDRESS");
                ConnectScreen.startConnecting(new TitleScreen(),mc,ServerAddress.parseString(address),
                    new ServerData("Test",address,ServerData.Type.OTHER),false,null);
            }
            if(mc.player==null || mc.getConnection()==null || !mc.getConnection().hasClientLoaded()) return;
            if(!connected){ connected=true; event("CONNECTED"); }
            try {
                Path file=box.resolve("input");
                if(!Files.exists(file) || Files.size(file)>4096)return;
                String line=Files.readString(file);
                if(prior.equals(line))return;
                prior=line;
                String command=line.substring(line.indexOf(' ')+1);
                if(command.startsWith("/"))mc.getConnection().sendCommand(command.substring(1));
                else mc.getConnection().sendChat(command);
            } catch(Exception e){throw new IllegalStateException(e);}
        });
    }
}
