package cc.research.irvalidation;

import cc.contract.Cells;
import cc.contract.Lookup.Body;
import cc.research.generationrequest.Contract.*;
import cc.research.providers.LocalModel;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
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

    public List<Instruction> validateLearned(String response) {
        if (response.getBytes(StandardCharsets.UTF_8).length > 4_096) {
            throw new IllegalArgumentException("at most 4,096 UTF-8 response bytes");
        }
        if (!(LocalModel.json(response) instanceof Map<?,?> shape)) {
            throw new IllegalArgumentException("one JSON program object");
        }
        if (!shape.keySet().equals(Set.of("version", "body"))) {
            throw new IllegalArgumentException(shape.containsKey("instructions")
                ? "the body field instead of instructions, with only version and body at the root"
                : "exactly version and body at the root");
        }
        if (!BigInteger.ONE.equals(shape.get("version"))) {
            throw new IllegalArgumentException("integer version 1");
        }
        var body = learned(shape.get("body"), 1);
        if (instructionCount(body) > 256) throw new IllegalArgumentException("instruction bound");
        return body;
    }

    private List<Instruction> learned(Object raw, int depth) {
        if (!(raw instanceof List<?> values) || values.isEmpty() || values.size() > 256 || depth > 4) {
            throw new IllegalArgumentException("model instructions");
        }
        var result = new ArrayList<Instruction>();
        for (var item : values) {
            if (item instanceof String name) {
                var op = Arrays.stream(Operation.values()).filter(value -> value.code().equals(name)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("unbound model operation"));
                result.add(op);
            } else if (item instanceof Map<?,?> block && block.keySet().equals(Set.of("repeat", "do"))
                    && "quantity".equals(block.get("repeat"))) {
                result.add(new Repeat(learned(block.get("do"), depth + 1)));
            } else if (item instanceof Map<?,?> block && block.keySet().equals(Set.of("if", "then"))
                    && block.get("if") instanceof String condition) {
                var fact = Arrays.stream(Fact.values()).filter(value -> value.name().toLowerCase(Locale.ROOT).equals(condition))
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("unbound model predicate"));
                result.add(new Guard(fact, learned(block.get("then"), depth + 1)));
            } else {
                throw new IllegalArgumentException("registered operation names as strings and supported instruction blocks");
            }
        }
        return List.copyOf(result);
    }

    private long instructionCount(List<Instruction> body) {
        long count = 0;
        for (var instruction : body) {
            count += switch (instruction) {
                case Operation op -> 1;
                case Repeat repeat -> 1 + 8 * instructionCount(repeat.body());
                case Guard guard -> 1 + instructionCount(guard.body());
            };
            if (count > 256) return count;
        }
        return count;
    }
}
