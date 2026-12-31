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
        var shape = programObject(response);
        if (!shape.keySet().equals(Set.of("version", "body"))) {
            throw new IllegalArgumentException(shape.containsKey("instructions")
                ? "the body field instead of instructions, with only version and body at the root"
                : "exactly version and body at the root");
        }
        if (!BigInteger.ONE.equals(shape.get("version"))) {
            throw new IllegalArgumentException("integer version 1");
        }
        return bounded(learned(shape.get("body"), 1, Format.SEQUENTIAL, null));
    }

    public List<Instruction> validateSharedTrip(String response) {
        var shape = programObject(response);
        if (!shape.keySet().equals(Set.of("version", "trip", "body"))
            || !BigInteger.TWO.equals(shape.get("version")) || !"shared".equals(shape.get("trip"))) {
            throw new IllegalArgumentException("integer version 2 with an explicit shared trip policy");
        }
        var body = learned(shape.get("body"), 1, Format.SHARED_TRIP, null);
        if (body.size() != 1 || !(body.getFirst() instanceof TripRepeat repeat) || repeat.bound() != TripBound.TRIP) {
            throw new IllegalArgumentException("one declared shared trip loop");
        }
        return bounded(body);
    }

    private static Map<?, ?> programObject(String response) {
        if (response.getBytes(StandardCharsets.UTF_8).length > 4_096) {
            throw new IllegalArgumentException("at most 4,096 UTF-8 response bytes");
        }
        if (!(LocalModel.json(response) instanceof Map<?,?> shape)) {
            throw new IllegalArgumentException("one JSON program object");
        }
        return shape;
    }

    private List<Instruction> bounded(List<Instruction> body) {
        if (instructionCount(body, 8) > 256) throw new IllegalArgumentException("instruction bound");
        return body;
    }

    private List<Instruction> learned(Object raw, int depth, Format format, TripBound scope) {
        int maxDepth = format == Format.SEQUENTIAL ? 4 : 5;
        if (!(raw instanceof List<?> values) || values.isEmpty() || values.size() > 256 || depth > maxDepth) {
            throw new IllegalArgumentException("model instructions");
        }
        var result = new ArrayList<Instruction>();
        for (var item : values) {
            if (item instanceof String name) {
                var op = Arrays.stream(Operation.values()).filter(value -> value.code().equals(name))
                    .filter(value -> format == Format.SHARED_TRIP || value != Operation.WALK_PICKUP).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("unbound model operation"));
                result.add(op);
            } else if (item instanceof Map<?,?> block && block.keySet().equals(Set.of("repeat", "do"))
                    && block.get("repeat") instanceof String bound) {
                if (format == Format.SEQUENTIAL && "quantity".equals(bound)) {
                    result.add(new Repeat(learned(block.get("do"), depth + 1, format, null)));
                } else if (format == Format.SHARED_TRIP) {
                    result.add(sharedRepeat(block.get("do"), bound, depth, scope));
                } else {
                    throw new IllegalArgumentException("registered operation names as strings and supported instruction blocks");
                }
            } else if (item instanceof Map<?,?> block && block.keySet().equals(Set.of("if", "then"))
                    && block.get("if") instanceof String condition) {
                var fact = Arrays.stream(Fact.values()).filter(value -> value.code().equals(condition))
                    .filter(value -> format == Format.SHARED_TRIP || value == Fact.MATURE || value == Fact.HOLDING || value == Fact.SPACE)
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("unbound model predicate"));
                result.add(new Guard(fact, learned(block.get("then"), depth + 1, format, scope)));
            } else {
                throw new IllegalArgumentException("registered operation names as strings and supported instruction blocks");
            }
        }
        return List.copyOf(result);
    }

    private TripRepeat sharedRepeat(Object body, String name, int depth, TripBound enclosing) {
        var bound = Arrays.stream(TripBound.values()).filter(value -> value.code().equals(name)).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("registered shared trip loop"));
        if (bound == TripBound.TRIP ? depth != 1 : enclosing != TripBound.TRIP) {
            throw new IllegalArgumentException("shared trip loop outside its scope");
        }
        return new TripRepeat(bound, learned(body, depth + 1, Format.SHARED_TRIP, bound));
    }

    public static int sharedInstructionBound(List<Instruction> body, int quantity) {
        if (quantity < 1 || quantity > 8) throw new IllegalArgumentException("ordered quantity");
        long bound = instructionCount(body, quantity);
        if (bound > 256) throw new IllegalArgumentException("instruction bound");
        return (int) bound;
    }

    private static long instructionCount(List<Instruction> body, int quantity) {
        long count = 0;
        for (var instruction : body) {
            count += switch (instruction) {
                case Operation op -> 1;
                case Repeat repeat -> 1 + quantity * instructionCount(repeat.body(), quantity);
                case TripRepeat repeat -> 1 + (repeat.bound() == TripBound.TRIP
                    ? Math.ceilDiv(quantity, 2) : Math.min(quantity, 2)) * instructionCount(repeat.body(), quantity);
                case Guard guard -> 1 + instructionCount(guard.body(), quantity);
            };
            if (count > 256) return count;
        }
        return count;
    }
}
