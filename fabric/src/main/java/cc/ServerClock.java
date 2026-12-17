package cc;

import cc.contract.Ports.Clock;
import net.minecraft.server.MinecraftServer;

public record ServerClock(MinecraftServer server) implements Clock {
    public long tick(){return server.getTickCount();}
}
