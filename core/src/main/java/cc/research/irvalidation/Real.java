package cc.research.irvalidation;

import cc.contract.Cells;
import cc.contract.Lookup.Body;
import cc.research.generationrequest.Contract.*;
import cc.research.generationrequest.OrderedCursor;
import cc.research.providers.LocalModel;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Bounded source instructions or a chain of unary target reads. */
public final class Real implements Contract {
    private enum BodyPolicy { SEQUENTIAL, SHARED_TRIP, SINGLE_RETURN }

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
        return bounded(learned(shape.get("body"), 1, BodyPolicy.SEQUENTIAL, null));
    }

    public List<Instruction> validateSharedTrip(String response) {
        var shape = programObject(response);
        if (!shape.keySet().equals(Set.of("version", "trip", "body"))
            || !BigInteger.TWO.equals(shape.get("version")) || !"shared".equals(shape.get("trip"))) {
            throw new IllegalArgumentException("integer version 2 with an explicit shared trip policy");
        }
        var body = learned(shape.get("body"), 1, BodyPolicy.SHARED_TRIP, null);
        if (body.size() != 1 || !(body.getFirst() instanceof TripRepeat repeat) || repeat.bound() != TripBound.TRIP) {
            throw new IllegalArgumentException("one declared shared trip loop");
        }
        return bounded(body);
    }

    public List<Instruction> validateSingleReturn(String response) {
        var shape = programObject(response);
        if (!shape.keySet().equals(Set.of("version", "trip", "body"))
            || !BigInteger.valueOf(3).equals(shape.get("version")) || !"single-return".equals(shape.get("trip"))) {
            throw new IllegalArgumentException("integer version 3 with an explicit single return");
        }
        var body = learned(shape.get("body"), 1, BodyPolicy.SINGLE_RETURN, null);
        if (body.size() != 2 || !(body.getFirst() instanceof TripRepeat visits) || visits.bound() != TripBound.VISIT
            || !section(visits.body(), Operation.WALK_SOURCE, TripBound.SOURCE_IN_VISIT)
            || !(body.getLast() instanceof Guard returning) || returning.condition() != Fact.CREDITED_STOCK_ON_TRIP
            || !section(returning.body(), Operation.WALK_DESTINATION, TripBound.HELD_ON_ROUTE)) {
            throw new IllegalArgumentException("declared source visits and one declared destination return");
        }
        return bounded(body);
    }

    private static boolean section(List<Instruction> body, Operation approach, TripBound loop) {
        return body.size() == 2 && body.getFirst() == approach
            && body.getLast() instanceof TripRepeat repeat && repeat.bound() == loop;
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

    private List<Instruction> learned(Object raw, int depth, BodyPolicy policy, TripBound scope) {
        int maxDepth = policy == BodyPolicy.SEQUENTIAL ? 4 : 5;
        if (!(raw instanceof List<?> values) || values.isEmpty() || values.size() > 256 || depth > maxDepth) {
            throw new IllegalArgumentException("model instructions");
        }
        var result = new ArrayList<Instruction>();
        for (var item : values) {
            if (item instanceof String name) {
                var op = Arrays.stream(Operation.values()).filter(value -> value.code().equals(name))
                    .filter(value -> policy == BodyPolicy.SINGLE_RETURN ? routeOperation(scope, value)
                        : policy == BodyPolicy.SHARED_TRIP || value != Operation.WALK_PICKUP).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("unbound model operation"));
                result.add(op);
            } else if (item instanceof Map<?,?> block && block.keySet().equals(Set.of("repeat", "do"))
                    && block.get("repeat") instanceof String bound) {
                if (policy == BodyPolicy.SEQUENTIAL && "quantity".equals(bound)) {
                    result.add(new Repeat(learned(block.get("do"), depth + 1, policy, null)));
                } else if (policy == BodyPolicy.SHARED_TRIP) {
                    result.add(sharedRepeat(block.get("do"), bound, depth, scope));
                } else if (policy == BodyPolicy.SINGLE_RETURN) {
                    result.add(routeRepeat(block.get("do"), bound, depth, scope));
                } else {
                    throw new IllegalArgumentException("registered operation names as strings and supported instruction blocks");
                }
            } else if (item instanceof Map<?,?> block && block.keySet().equals(Set.of("if", "then"))
                    && block.get("if") instanceof String condition) {
                var fact = policy == BodyPolicy.SINGLE_RETURN ? routeFact(condition, scope)
                    : Arrays.stream(Fact.values()).filter(value -> value.code().equals(condition))
                        .filter(value -> policy == BodyPolicy.SHARED_TRIP || value == Fact.MATURE
                            || value == Fact.HOLDING || value == Fact.SPACE)
                        .findFirst().orElseThrow(() -> new IllegalArgumentException("unbound model predicate"));
                boolean confirmedContact = policy == BodyPolicy.SINGLE_RETURN && fact == Fact.PICKUP_APPROACH_REQUIRED;
                result.add(new Guard(fact, learned(block.get("then"), depth + 1, policy, scope), confirmedContact));
            } else {
                throw new IllegalArgumentException("registered operation names as strings and supported instruction blocks");
            }
        }
        return List.copyOf(result);
    }

    private TripRepeat sharedRepeat(Object body, String name, int depth, TripBound enclosing) {
        var bound = List.of(TripBound.TRIP, TripBound.SOURCE_IN_TRIP, TripBound.HELD_IN_TRIP).stream()
            .filter(value -> value.code().equals(name)).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("registered shared trip loop"));
        if (bound == TripBound.TRIP ? depth != 1 : enclosing != TripBound.TRIP) {
            throw new IllegalArgumentException("shared trip loop outside its scope");
        }
        return new TripRepeat(bound, learned(body, depth + 1, BodyPolicy.SHARED_TRIP, bound));
    }

    private TripRepeat routeRepeat(Object body, String name, int depth, TripBound enclosing) {
        TripBound bound = switch (name) {
            case "visit" -> depth == 1 && enclosing == null ? TripBound.VISIT : null;
            case "source-in-visit" -> depth == 2 && enclosing == TripBound.VISIT ? TripBound.SOURCE_IN_VISIT : null;
            case "held-on-route" -> depth == 2 && enclosing == null ? TripBound.HELD_ON_ROUTE : null;
            default -> null;
        };
        if (bound == null) throw new IllegalArgumentException("single-return loop outside its scope");
        return new TripRepeat(bound, learned(body, depth + 1, BodyPolicy.SINGLE_RETURN, bound));
    }

    private static boolean routeOperation(TripBound scope, Operation value) {
        return switch (scope) {
            case null -> value == Operation.WALK_DESTINATION;
            case VISIT -> value == Operation.WALK_SOURCE;
            case SOURCE_IN_VISIT -> value == Operation.OBSERVE || value == Operation.HARVEST || value == Operation.PICKUP;
            case HELD_ON_ROUTE -> value == Operation.INVENTORY || value == Operation.TRANSFER;
            default -> false;
        };
    }

    private static Fact routeFact(String name, TripBound scope) {
        Fact fact = switch (name) {
            case "mature" -> scope == TripBound.SOURCE_IN_VISIT ? Fact.MATURE : null;
            case "pickup-contact-confirmed" -> scope == TripBound.SOURCE_IN_VISIT ? Fact.PICKUP_APPROACH_REQUIRED : null;
            case "credited-stock-on-route" -> scope == null ? Fact.CREDITED_STOCK_ON_TRIP : null;
            case "holding" -> scope == TripBound.HELD_ON_ROUTE ? Fact.HOLDING : null;
            default -> null;
        };
        if (fact == null) throw new IllegalArgumentException("single-return predicate outside its scope");
        return fact;
    }

    public static int sharedInstructionBound(List<Instruction> body, int quantity) {
        if (quantity < 1 || quantity > 8) throw new IllegalArgumentException("ordered quantity");
        long bound = instructionCount(body, quantity);
        if (bound > 256) throw new IllegalArgumentException("instruction bound");
        return (int) bound;
    }

    public static int singleReturnInstructionBound(List<Instruction> body, int quantity, List<Integer> visitSizes) {
        var visits = List.copyOf(visitSizes);
        var cursor = new OrderedCursor(body, quantity, visits, () -> visits.stream().mapToInt(Integer::intValue).sum());
        int last = 0;
        for (;;) {
            switch (cursor.next()) {
                case OrderedCursor.Command command -> {
                    last = command.ordinal();
                    cursor.complete(command);
                }
                case OrderedCursor.Condition condition -> {
                    last = condition.ordinal();
                    cursor.observe(condition, true);
                }
                case OrderedCursor.Finished finished -> {
                    if (finished != OrderedCursor.Finished.END || last == 0) {
                        throw new IllegalArgumentException("ordered instruction bound");
                    }
                    return last;
                }
            }
        }
    }

    private static long instructionCount(List<Instruction> body, int quantity) {
        long count = 0;
        for (var instruction : body) {
            count += switch (instruction) {
                case Operation op -> 1;
                case Repeat repeat -> 1 + quantity * instructionCount(repeat.body(), quantity);
                case TripRepeat repeat -> 1 + repetitions(repeat.bound(), quantity) * instructionCount(repeat.body(), quantity);
                case Guard guard -> 1 + instructionCount(guard.body(), quantity);
            };
            if (count > 256) return count;
        }
        return count;
    }

    private static int repetitions(TripBound bound, int quantity) {
        return switch (bound) {
            case TRIP -> Math.ceilDiv(quantity, 2);
            case SOURCE_IN_TRIP, HELD_IN_TRIP, SOURCE_IN_VISIT -> Math.min(quantity, 2);
            case VISIT, HELD_ON_ROUTE -> quantity;
        };
    }
}
