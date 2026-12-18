package cc.adapter;
import cc.contract.Ports.Clock;
public final class HostClock implements Clock {
    private long current;
    public void advance(){current++;}
    public long tick(){return current;}
}
