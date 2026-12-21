package cc.client;

import java.nio.file.*;
import java.util.stream.Collectors;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;

public final class ClientDriver implements ClientModInitializer {
    private final Path box=Path.of(System.getenv("CC_BOX"));
    private boolean connected, leaveOnAdmission;
    private String prior="";
    private synchronized void event(String text) {
        try {
            Files.writeString(box.resolve("output"),text.replace('\n',' ')+"\n",
                              StandardOpenOption.CREATE,StandardOpenOption.APPEND);
        } catch (Exception ex) { throw new IllegalStateException(ex); }
    }
    public void onInitializeClient() {
        event("INITIALIZED");
        ClientReceiveMessageEvents.GAME.register((message,overlay)->{
            String text=message.getString();
            event(text);
            if(leaveOnAdmission && text.startsWith("accepted run ")){
                leaveOnAdmission=false;
                Minecraft.getInstance().getConnection().getConnection().disconnect(Component.literal("reconnect test"));
                event("DISCONNECTED");
            }
        });
        ClientReceiveMessageEvents.CHAT.register((message,signed,sender,params,time)->event(message.getString()));
        ClientTickEvents.END_CLIENT_TICK.register(mc->{
            if(mc.player==null || mc.getConnection()==null || !mc.getConnection().hasClientLoaded()) return;
            if(!connected){ connected=true; event("CONNECTED"); }
            try {
                Path file=box.resolve("input");
                if(!Files.exists(file) || Files.size(file)>4096)return;
                String line=Files.readString(file);
                if(prior.equals(line))return;
                prior=line;
                String command=line.substring(line.indexOf(' ')+1);
                if(command.startsWith("!suggest ")){
                    var connection=mc.getConnection();
                    var source=connection.getSuggestionsProvider();
                    var text=command.substring(9);
                    // Request a real server completion packet even for an empty result.
                    var context=connection.getCommands().parse(text,source).getContext().build(text);
                    source.customSuggestion(context).thenAccept(result->event("SUGGEST "+
                        result.getList().stream().map(s->s.getText()).collect(Collectors.joining(","))));
                    return;
                }
                if(command.startsWith("!leave /")){
                    leaveOnAdmission=true;
                    command=command.substring(7);
                }
                if(command.startsWith("/"))mc.getConnection().sendCommand(command.substring(1));
                else mc.getConnection().sendChat(command);
            } catch(Exception e){throw new IllegalStateException(e);}
        });
    }
}
