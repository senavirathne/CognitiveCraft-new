package cc.research.irvalidation;

import cc.contract.Cells;
import cc.contract.Lookup.Body;
import java.util.*;

/** Bounded source instructions or a chain of unary target reads. */
public final class Real implements Contract {
    public Cells.Program validate(String key,String pin,List<String> instructions){
        if(instructions.isEmpty() || instructions.size()>4)throw new IllegalArgumentException("program depth");
        var bodies=new ArrayList<Body>();
        for(var token:instructions.reversed()){
            String opcode=switch(token){
                case "REPEAT:quantity" -> "REPEAT quantity";
                case "HARVEST:source" -> "HARVEST source";
                case "PICKUP:yield" -> "PICKUP yield";
                case "DEPOSIT:destination" -> "DEPOSIT destination";
                case "MOVE:source" -> "MOVE source";
                case "SELECT:source" -> "SELECT source";
                case "READ:target" -> "READ target";
                case "READ:inventory" -> "READ inventory";
                case "CALL:target" -> "CALL target";
                default -> throw new IllegalArgumentException("unknown or unbound operation");
            };
            var dependencies=bodies.isEmpty()?List.<String>of():List.of(Cells.digest(bodies.getFirst()));
            bodies.addFirst(new Body(key,1,1,opcode,dependencies));
        }
        return new Cells.Program(pin,bodies);
    }
}
