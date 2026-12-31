package cc.adapter;

import cc.contract.Types.*;
import cc.contract.Outcomes.Certainty;
import cc.execution.harvest.Contract.Drop;
import cc.execution.inventoryread.Contract.Slot;
import cc.execution.inventoryread.Contract.Stock;
import cc.execution.pickup.Contract.*;
import cc.platform.Lifecycle;
import java.io.*;
import java.util.*;

/** Version 11 extends the exact harvest envelope without changing any previous encoding. */
final class PickupCodec {
    private PickupCodec(){}
    static boolean pickup(Answer answer){return answer==Answer.PICKED_UP || answer==Answer.PICKUP_REFUSED;}
    static Ticket ticket(Status row){return row.pickup().map(Report::ticket).orElse(null);}
    private static void drop(DataOutputStream out,Drop d)throws IOException{
        out.writeUTF(d.entity().toString());out.writeUTF(d.item());out.writeInt(d.count());
    }
    private static Drop drop(DataInputStream in)throws IOException{
        return new Drop(UUID.fromString(in.readUTF()),in.readUTF(),in.readInt());
    }
    static void stock(DataOutputStream out,Stock s)throws IOException{
        out.writeUTF(s.actor().toString());out.writeInt(s.slots().size());
        for(var slot:s.slots()){out.writeUTF(slot.item());out.writeInt(slot.count());}
    }
    static Stock stock(DataInputStream in)throws IOException{
        var actor=UUID.fromString(in.readUTF());int size=in.readInt();
        if(size<1 || size>64)throw new IOException("pickup inventory");
        var slots=new ArrayList<Slot>(size);
        for(int i=0;i<size;i++)slots.add(new Slot(in.readUTF(),in.readInt()));
        return new Stock(actor,slots);
    }
    static void write(DataOutputStream out,Status status)throws IOException{
        write(out, status.pickup().orElse(null));
    }

    static void write(DataOutputStream out, Report r) throws IOException {
        out.writeBoolean(r != null);
        if (r == null) return;
        out.writeUTF(r.ticket().operation().toString());drop(out,r.ticket().source());
        out.writeUTF(r.outcome().name());out.writeBoolean(r.change().isPresent());
        if(r.change().isEmpty())return;
        var c=r.change().get();
        out.writeLong(c.tick());stock(out,c.before());stock(out,c.after());
        out.writeBoolean(c.residual().isPresent());
        if(c.residual().isPresent())drop(out,c.residual().get());
    }
    static Report read(DataInputStream in,cc.execution.harvest.Contract.Report origin)throws IOException{
        if(!in.readBoolean())return null;
        var ticket=new Ticket(origin,UUID.fromString(in.readUTF()),drop(in));
        var outcome=Outcome.valueOf(in.readUTF());
        if(!in.readBoolean())return new Report(ticket,outcome);
        var change=new Change(ticket,in.readLong(),stock(in),stock(in),
            in.readBoolean()?Optional.of(drop(in)):Optional.empty());
        return new Report(ticket,outcome,Optional.of(change));
    }
    static Status bind(Status base,Status row){
        if(row.pickup().isPresent())return Lifecycle.attach(base,row.pickup().get());
        return row.harvest().map(r->Lifecycle.attach(base,r)).orElseGet(()->
            row.motion().map(r->Lifecycle.attach(base,r)).orElse(base));
    }
    static void validate(Snapshot s)throws IOException{
        var row=s.status();
        var r=row.pickup().orElseThrow();
        var h=r.ticket().origin().ticket();
        boolean original=s.epoch()==h.epoch() && s.generation()==h.generation();
        if(!s.scope().equals(h.scope()) || !row.run().equals(h.run()) || !row.trace().equals(h.trace()) ||
            s.epoch()<h.epoch() || s.generation()<h.generation() || Lifecycle.refused(row))
            throw new IOException("pickup context");
        if(r.outcome()==Outcome.ARMED){
            if(!original || s.revision()!=1 || row.phase()!=Phase.PENDING || row.remaining()!=400 ||
                !row.stages().isEmpty() || row.terminal().isPresent() || row.reply().isPresent())
                throw new IOException("pickup intent");
            return;
        }
        if(s.revision()!=2 || row.phase()!=Phase.CLOSED || row.terminal().isEmpty())
            throw new IOException("pickup closure");
        var terminal=row.terminal().get();
        if(r.outcome()==Outcome.UNCERTAIN){
            if(!row.stages().isEmpty() || row.remaining()!=0 || row.reply().isPresent() ||
                terminal.effects().certainty()!=Certainty.UNCERTAIN)throw new IOException("pickup uncertainty");
            return;
        }
        var from=r.ticket().origin().change().orElseThrow().tick();
        if(row.stages().size()!=5 || row.stages().get(3).owner()!=Component.Research ||
            row.stages().getLast().ticks()!=from-(h.deadline()-400) || row.remaining()>h.deadline()-from ||
            terminal.effects().certainty()!=Certainty.PARTIAL)throw new IOException("pickup stages");
        if(row.reply().isEmpty()){
            var base=Lifecycle.transition(row.run(),row.trace(),Phase.CLOSED,row.stages(),row.remaining(),
                Lifecycle.end(terminal.shell(),terminal.reason(),row.stages()));
            if(r.outcome()!=Outcome.DENIED || !row.equals(Lifecycle.attach(base,r)))
                throw new IOException("pickup stop");
            return;
        }
        if(!original || row.remaining()<=120 ||
            row.reply().get().answer()!=(r.held()==1?Answer.PICKED_UP:Answer.PICKUP_REFUSED) ||
            r.held()==1 && h.deadline()-row.remaining()!=r.change().orElseThrow().tick())
            throw new IOException("pickup result");
    }
}
