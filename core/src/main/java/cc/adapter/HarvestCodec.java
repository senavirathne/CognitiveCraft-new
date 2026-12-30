package cc.adapter;

import java.io.*;
import java.util.*;
import cc.contract.Cells.State;
import cc.contract.Types.*;
import cc.contract.Tasks.*;
import cc.execution.harvest.Contract.*;
import cc.platform.Lifecycle;

/** This envelope records the exact operator binding at acceptance and its one outcome. */
final class HarvestCodec {
    private HarvestCodec(){}
    static Ticket ticket(Status row){return row.harvest().map(Report::ticket).orElse(null);}
    static boolean harvest(Answer answer){return answer==Answer.HARVESTED || answer==Answer.HARVEST_REFUSED;}
    private static void point(DataOutputStream out,Point p)throws IOException{
        out.writeInt(p.x());out.writeInt(p.y());out.writeInt(p.z());
    }
    private static Point point(DataInputStream in)throws IOException{
        return new Point(in.readInt(),in.readInt(),in.readInt());
    }
    private static void state(DataOutputStream out,State value)throws IOException{
        out.writeUTF(value.block());out.writeInt(value.properties().size());
        for(var pair:value.properties().entrySet()){out.writeUTF(pair.getKey());out.writeUTF(pair.getValue());}
    }
    private static State state(DataInputStream in)throws IOException{
        var block=in.readUTF();int count=in.readInt();
        if(count<0 || count>32)throw new IOException("property count");
        var properties=new TreeMap<String,String>();
        for(int i=0;i<count;i++)
            if(properties.put(in.readUTF(),in.readUTF())!=null)throw new IOException("duplicate property");
        return new State(block,properties);
    }
    static void write(DataOutputStream out,Report report)throws IOException{
        var t=report.ticket();var g=t.grant();
        out.writeLong(t.epoch());out.writeLong(t.generation());out.writeLong(t.deadline());
        out.writeUTF(t.pin());out.writeUTF(g.actor().toString());out.writeUTF(g.dimension());out.writeUTF(g.key());
        out.writeUTF(g.crop());out.writeUTF(g.item());out.writeUTF(g.source());point(out,g.first());
        out.writeUTF(g.destination());point(out,g.target());out.writeUTF(report.outcome().name());
        out.writeBoolean(report.change().isPresent());
        if(report.change().isEmpty())return;
        var c=report.change().get();
        out.writeLong(c.tick());out.writeLong(c.revision());state(out,c.before());state(out,c.after());
        out.writeInt(c.drops().size());
        for(var d:c.drops()){out.writeUTF(d.entity().toString());out.writeUTF(d.item());out.writeInt(d.count());}
    }
    static Report read(DataInputStream in,Scope scope,UUID run,UUID trace)throws IOException{
        long epoch=in.readLong(),generation=in.readLong(),deadline=in.readLong();
        var pin=in.readUTF();
        var g=new Grant(scope.world(),scope.principal(),UUID.fromString(in.readUTF()),in.readUTF(),
            in.readUTF(),in.readUTF(),in.readUTF(),in.readUTF(),point(in),1,1,in.readUTF(),point(in));
        var t=new Ticket(scope,run,trace,epoch,generation,deadline,g,pin);
        var outcome=Outcome.valueOf(in.readUTF());
        if(!in.readBoolean())return new Report(t,outcome);
        long tick=in.readLong(),revision=in.readLong();
        var before=state(in);var after=state(in);int count=in.readInt();
        if(count<0 || count>64)throw new IOException("harvest yield");
        var drops=new ArrayList<Drop>(count);
        for(int i=0;i<count;i++)drops.add(new Drop(UUID.fromString(in.readUTF()),in.readUTF(),in.readInt()));
        return new Report(t,outcome,Optional.of(new Change(t,tick,revision,before,after,drops)));
    }
    static void validate(Snapshot s)throws IOException{
        var status=s.status();
        if(status.pickup().isPresent()){
            PickupCodec.validate(s);
            return;
        }
        var answer=status.reply().map(CommandReply::answer).orElse(null);
        if(PickupCodec.pickup(answer))throw new IOException("missing pickup");
        if(status.harvest().isEmpty()){
            if(harvest(answer))throw new IOException("missing harvest");
            return;
        }
        var r=status.harvest().get();
        var t=r.ticket();
        boolean armed=r.outcome()==Outcome.ARMED,unknown=r.outcome()==Outcome.UNCERTAIN;
        if(t.collecting() && r.outcome()==Outcome.HARVESTED ||
            !t.scope().equals(s.scope()) || !status.run().equals(t.run()) || !status.trace().equals(t.trace()) ||
            s.epoch()<t.epoch() || s.generation()<t.generation() || s.revision()!=(armed?1:2) ||
            status.phase()!=(armed?Phase.PENDING:Phase.CLOSED) || armed && status.remaining()!=400 ||
            (armed || answer!=null) && (s.generation()!=t.generation() || s.epoch()!=t.epoch()) ||
            Lifecycle.refused(status) || unknown!=status.terminal().map(end->
                end.effects().certainty()==cc.contract.Outcomes.Certainty.UNCERTAIN).orElse(false) ||
            (r.outcome()==Outcome.HARVESTED)!=(answer==Answer.HARVESTED) ||
            answer!=null && !harvest(answer) && (r.outcome()!=Outcome.DENIED ||
                !(answer==Answer.CELL_REFUSED || answer==Answer.CELL_NO_MODEL ||
                    answer.name().startsWith("LOOKUP_") || answer.name().startsWith("TASK_"))) ||
            harvest(answer) && (status.stages().size()!=5 || status.stages().get(3).owner()!=Component.Research ||
                unknown || armed || status.remaining()<=120 || status.stages().getLast().ticks()!=400-status.remaining()) ||
            answer==Answer.HARVESTED && status.remaining()!=t.deadline()-r.change().orElseThrow().tick())
            throw new IOException("unbound harvest");
    }
}
