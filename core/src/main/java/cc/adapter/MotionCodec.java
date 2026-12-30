package cc.adapter;

import java.io.*;
import java.util.*;
import cc.contract.Types.*;
import cc.contract.Tasks.*;
import cc.execution.movement.Contract.*;
import cc.platform.Lifecycle;

/** Read version 8 as written. Version 9 also records the boundary between work and cleanup. */
final class MotionCodec {
    private MotionCodec(){}
    static Ticket ticket(Status status){return status.motion().map(Report::ticket).orElse(null);}
    private static void point(DataOutputStream out,Point p)throws IOException{
        out.writeInt(p.x());out.writeInt(p.y());out.writeInt(p.z());
    }
    private static Point point(DataInputStream in)throws IOException{
        return new Point(in.readInt(),in.readInt(),in.readInt());
    }
    static void write(DataOutputStream out,Report report)throws IOException{
        var t=report.ticket();var g=t.grant();
        out.writeLong(t.epoch());out.writeLong(t.generation());out.writeLong(t.deadline());
        out.writeUTF(t.pin());out.writeUTF(g.actor().toString());out.writeUTF(g.dimension());out.writeUTF(g.key());
        out.writeUTF(g.crop());out.writeUTF(g.item());out.writeUTF(g.source());point(out,g.first());
        out.writeUTF(g.destination());point(out,g.target());
        if(report.workSamples()>=0){
            out.writeInt(report.workSamples());out.writeBoolean(report.stopped());
        }
        out.writeUTF(report.outcome().name());out.writeInt(report.samples().size());
        for(var p:report.samples()){
            out.writeLong(p.tick());out.writeDouble(p.x());out.writeDouble(p.y());out.writeDouble(p.z());
        }
    }
    static Report read(DataInputStream in,Scope scope,UUID run,UUID trace,boolean bounded)throws IOException{
        long epoch=in.readLong(),generation=in.readLong(),deadline=in.readLong();
        var pin=in.readUTF();
        var grant=new Grant(scope.world(),scope.principal(),UUID.fromString(in.readUTF()),in.readUTF(),
            in.readUTF(),in.readUTF(),in.readUTF(),in.readUTF(),point(in),1,1,in.readUTF(),point(in));
        var t=new Ticket(scope,run,trace,epoch,generation,deadline,grant,pin);
        int work=bounded?in.readInt():-1;
        if(bounded && (work<1 || work>41))throw new IOException("work sample count");
        boolean stopped=bounded && in.readBoolean();
        var outcome=Outcome.valueOf(in.readUTF());
        int size=in.readInt();
        if(size<0 || size>(bounded?61:41))throw new IOException("path length");
        var samples=new ArrayList<Position>(size);
        for(int i=0;i<size;i++)samples.add(new Position(in.readLong(),in.readDouble(),in.readDouble(),in.readDouble()));
        return new Report(t,outcome,samples,work,stopped);
    }
    static boolean movement(Answer a){return a==Answer.MOVE_ARRIVED || a==Answer.MOVE_STOPPED;}
    static void validate(Snapshot s)throws IOException{
        var status=s.status();
        var answer=status.reply().map(CommandReply::answer).orElse(null);
        if(status.motion().isEmpty()){
            if(movement(answer))throw new IOException("missing motion");
            return;
        }
        var r=status.motion().get();
        var t=r.ticket();
        boolean armed=r.outcome()==Outcome.ARMED;
        boolean unknown=r.outcome()==Outcome.UNCERTAIN;
        if(!t.scope().equals(s.scope()) || !status.run().equals(t.run()) || !status.trace().equals(t.trace()) ||
            s.epoch()<t.epoch() || s.generation()<t.generation() || s.revision()!=(armed?1:2) ||
            status.phase()!=(armed?Phase.PENDING:Phase.CLOSED) || armed && status.remaining()!=400 ||
            (armed || answer!=null) && (s.generation()!=t.generation() || s.epoch()!=t.epoch()) ||
            Lifecycle.refused(status) || unknown!=status.terminal().map(end->
                end.effects().certainty()==cc.contract.Outcomes.Certainty.UNCERTAIN).orElse(false) ||
            (r.outcome()==Outcome.ARRIVED)!=(answer==Answer.MOVE_ARRIVED) ||
            answer!=null && !movement(answer) && (r.outcome()!=Outcome.DENIED ||
                !(answer==Answer.CELL_REFUSED || answer==Answer.CELL_NO_MODEL ||
                    answer.name().startsWith("LOOKUP_") || answer.name().startsWith("TASK_"))) ||
            movement(answer) && (status.stages().size()!=5 || status.stages().get(3).owner()!=Component.Research ||
                r.outcome()==Outcome.CANCELLED || unknown || armed))
            throw new IOException("motion identity");
        if(!r.samples().isEmpty() && !unknown &&
            (status.stages().size()!=5 || status.stages().get(3).owner()!=Component.Research ||
            status.stages().getLast().ticks()!=400+r.samples().getFirst().tick()-t.deadline() ||
            status.remaining()!=t.deadline()-r.samples().getLast().tick()))throw new IOException("motion timing");
    }
}
