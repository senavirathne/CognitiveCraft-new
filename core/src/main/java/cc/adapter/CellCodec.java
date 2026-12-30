package cc.adapter;

import cc.contract.Cells;
import cc.contract.Cells.*;
import cc.contract.Lookup.*;
import cc.contract.Tasks.Point;
import cc.contract.Types.*;
import java.io.*;
import java.util.*;

/** Canonical closed encoding. The enclosing journal authenticates the committed prefix. */
final class CellCodec {
    private CellCodec(){}
    private static void uuid(DataOutputStream out,UUID id)throws IOException{
        out.writeLong(id.getMostSignificantBits());out.writeLong(id.getLeastSignificantBits());
    }
    private static UUID uuid(DataInputStream in)throws IOException{return new UUID(in.readLong(),in.readLong());}
    private static void state(DataOutputStream out,State value)throws IOException{
        out.writeUTF(value.block());out.writeInt(value.properties().size());
        for(var pair:value.properties().entrySet()){out.writeUTF(pair.getKey());out.writeUTF(pair.getValue());}
    }
    private static State state(DataInputStream in)throws IOException{
        var block=in.readUTF();
        int n=in.readInt();
        if(n<0 || n>32)throw new IOException("property count");
        var properties=new TreeMap<String,String>();
        for(int i=0;i<n;i++){
            var key=in.readUTF();
            if(!properties.isEmpty() && properties.lastKey().compareTo(key)>=0)throw new IOException("property order");
            properties.put(key,in.readUTF());
        }
        return new State(block,properties);
    }
    static void write(DataOutputStream out,Result value)throws IOException{
        var scope=value.key().scope();
        uuid(out,scope.world());uuid(out,scope.principal());uuid(out,scope.domain());
        uuid(out,value.key().actor());out.writeUTF(value.key().capability());
        var method=value.program();
        out.writeUTF(method.pin());out.writeInt(method.bodies().size());
        for(var body:method.bodies())Cells.canonical(out,body);
        out.writeLong(value.expected());uuid(out,value.decision());uuid(out,value.run());
        out.writeLong(value.epoch());out.writeLong(value.generation());
        out.writeLong(value.tick());out.writeLong(value.deadline());out.writeUTF(value.dimension());
        var point=value.point();
        out.writeInt(point.x());out.writeInt(point.y());out.writeInt(point.z());out.writeLong(value.revision());
        state(out,value.observed());state(out,value.witness());
    }
    static Result read(DataInputStream in)throws IOException{
        var scope=new Scope(uuid(in),uuid(in),uuid(in),Mode.PRODUCTION);
        var key=new Key(scope,uuid(in),in.readUTF());
        var pin=in.readUTF();
        int n=in.readInt();
        if(n<1 || n>4)throw new IOException("method length");
        var bodies=new ArrayList<Body>();
        for(int i=0;i<n;i++){
            var capability=in.readUTF();int ir=in.readInt(),runtime=in.readInt();
            var program=in.readUTF();int count=in.readInt();
            if(count<0 || count>1)throw new IOException("call arity");
            bodies.add(new Body(capability,ir,runtime,program,count==0?List.of():List.of(in.readUTF())));
        }
        return new Result(key,new Program(pin,bodies),in.readLong(),uuid(in),uuid(in),
            in.readLong(),in.readLong(),in.readLong(),in.readLong(),in.readUTF(),
            new Point(in.readInt(),in.readInt(),in.readInt()),in.readLong(),state(in),state(in));
    }
}
