package cc.research.generationrequest;

import cc.research.providers.LocalModel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** Prompt and conserving checks for the bounded, portable wheat vocabulary. */
public final class Real implements Contract {
    private static final int MAX_INSTRUCTIONS = 256;
    private static final int MAX_EFFECTS = 32;
    private static final int MAX_TRAVEL = 32;
    private static final List<List<Operation>> UNIT_CHOICES = choices();

    @Override
    public byte[] encode(int quantity, Optional<Failure> failure) {
        requireQuantity(quantity);
        String operations = Arrays.stream(Operation.values())
            .map(op -> op.code() + ": " + op.description()).collect(Collectors.joining("\n"));
        String feedback = failure.map(item -> "\nThe prior proposal failed at "
            + item.operation().map(Operation::code).orElse("validation") + ". Required: " + item.prerequisite()
            + ". Remaining fresh deliveries: " + item.remaining()
            + ". Upper bound for confirmed fresh deliveries in that attempt: " + item.maximumQuantity() + ".").orElse("");
        String prompt = """
            Create a reusable ordered procedure to harvest mature wheat and deposit the requested quantity.
            The current request is for %d. Actor, source, destination and quantity are bindings at use.
            Credit only new attributed wheat. An unavailable prerequisite stops the work.
            Return exactly version and body. The body contains one repeat block.
            Set repeat to "quantity". In do, choose the order of the registered operation names for one unit.
            Each unit needs its own mature observation, fresh drop, pickup, fresh inventory reading and credit.
            The response schema lists several allowed position choices. Each operation must appear once per unit.
            Collecting a drop invalidates any earlier inventory reading. A transfer requires a reading after pickup.
            Check the prerequisites in your chosen order. Use the same body for the quantity bound at execution.
            Keep at most 256 expanded instructions, 32 action attempts and 32 blocks of travel.
            Operations and prerequisites:
            %s%s
            """.formatted(quantity, operations, feedback);
        String packet = """
            {"model":%s,"stream":false,"format":%s,"keep_alive":"20m",
             "options":{"temperature":0,"seed":17,"num_thread":2,"num_predict":1024},
             "messages":[{"role":"user","content":%s}]}
            """.formatted(quote(LocalModel.TAG), format(), quote(prompt));
        return packet.getBytes(StandardCharsets.UTF_8);
    }

    private static String format() {
        String positions = UNIT_CHOICES.stream().map(Real::operationSchema).collect(Collectors.joining(","));
        int width = UNIT_CHOICES.size();
        return String.format(Locale.ROOT, """
            {"type":"object","additionalProperties":false,"required":["version","body"],
             "properties":{"version":{"type":"integer","enum":[1]},
              "body":{"type":"array","minItems":1,"maxItems":1,"items":{
                "type":"object","additionalProperties":false,"required":["repeat","do"],
                "properties":{"repeat":{"type":"string","enum":["quantity"]},
                  "do":{"type":"array","minItems":%d,"maxItems":%d,"prefixItems":[%s]}}}}}}
            """, width, width, positions);
    }

    private static String operationSchema(List<Operation> operations) {
        return operations.stream().map(operation -> quote(operation.code()))
            .collect(Collectors.joining(",", "{\"type\":\"string\",\"enum\":[", "]}"));
    }

    private enum Prerequisite { SOURCE, DESTINATION, RIPE, DROP, FRESH, STOCK, CREDIT }

    private record Effect(Set<Prerequisite> needs, Prerequisite adds, Set<Prerequisite> clears) {
        Set<Prerequisite> after(Set<Prerequisite> current) {
            var next = EnumSet.noneOf(Prerequisite.class);
            next.addAll(current);
            next.removeAll(clears);
            next.add(adds);
            return next;
        }
    }

    private static Effect effect(Operation operation) {
        return switch (operation) {
            case WALK_SOURCE -> new Effect(Set.of(), Prerequisite.SOURCE, Set.of(Prerequisite.DESTINATION));
            case WALK_DESTINATION -> new Effect(Set.of(), Prerequisite.DESTINATION, Set.of(Prerequisite.SOURCE));
            case OBSERVE -> new Effect(Set.of(), Prerequisite.RIPE, Set.of());
            case HARVEST -> new Effect(Set.of(Prerequisite.SOURCE, Prerequisite.RIPE), Prerequisite.DROP,
                Set.of(Prerequisite.RIPE));
            case PICKUP -> new Effect(Set.of(Prerequisite.SOURCE, Prerequisite.DROP), Prerequisite.FRESH,
                Set.of(Prerequisite.DROP, Prerequisite.STOCK));
            case INVENTORY -> new Effect(Set.of(Prerequisite.FRESH), Prerequisite.STOCK, Set.of());
            case TRANSFER -> new Effect(Set.of(Prerequisite.DESTINATION, Prerequisite.FRESH, Prerequisite.STOCK),
                Prerequisite.CREDIT, Set.of(Prerequisite.FRESH, Prerequisite.STOCK));
        };
    }

    private record Edge(Set<Prerequisite> before, Operation operation, Set<Prerequisite> after) {}

    private static List<List<Operation>> choices() {
        Set<Set<Prerequisite>> frontier = Set.of(Set.of());
        var seen = new HashSet<>(frontier);
        var layers = new ArrayList<List<Edge>>();
        while (!frontier.isEmpty()) {
            var edges = new ArrayList<Edge>();
            var next = new HashSet<Set<Prerequisite>>();
            for (var state : frontier) {
                for (var operation : Operation.values()) {
                    var effect = effect(operation);
                    if (!state.containsAll(effect.needs())) continue;
                    var changed = effect.after(state);
                    if (seen.contains(changed)) continue;
                    edges.add(new Edge(state, operation, changed));
                    next.add(changed);
                }
            }
            layers.add(edges);
            var viable = next.stream().filter(state -> state.contains(Prerequisite.CREDIT)).collect(Collectors.toSet());
            if (!viable.isEmpty()) {
                var slots = new ArrayList<List<Operation>>();
                for (var layer : layers.reversed()) {
                    var before = new HashSet<Set<Prerequisite>>();
                    var operations = EnumSet.noneOf(Operation.class);
                    for (var edge : layer) {
                        if (!viable.contains(edge.after())) continue;
                        before.add(edge.before());
                        operations.add(edge.operation());
                    }
                    slots.add(List.copyOf(operations));
                    viable = before;
                }
                return List.copyOf(slots.reversed());
            }
            seen.addAll(next);
            frontier = next;
        }
        throw new IllegalStateException("no reachable delivery from the registered prerequisites");
    }

    private static int comparisonQuantity(int quantity) { return quantity == 2 ? 3 : 2; }

    private static String quote(String text) {
        var value = new StringBuilder("\"");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '\\', '"' -> value.append('\\').append(c);
                case '\n' -> value.append("\\n");
                case '\t' -> value.append("\\t");
                case '\r' -> value.append("\\r");
                default -> {
                    if (c < 0x20) throw new IllegalArgumentException("invalid prompt character");
                    value.append(c);
                }
            }
        }
        return value.append('"').toString();
    }

    @Override
    public Evaluation check(String response, int quantity) {
        requireQuantity(quantity);
        final List<Instruction> body;
        try {
            body = new cc.research.irvalidation.Real().validateLearned(response);
        } catch (IllegalArgumentException rejected) {
            return new Failure(rejected.getMessage(), Optional.empty(), quantity, 0);
        }
        int other = comparisonQuantity(quantity);
        var cases = List.of(new Fixture(quantity, quantity, 0, 0, quantity + 1, Stop.COMPLETE),
            new Fixture(other, other, 6, 11, other + 2, Stop.COMPLETE),
            new Fixture(quantity, quantity - 1, 5, 8, quantity + 1, Stop.IMMATURE),
            new Fixture(quantity, quantity, 3, 12, 0, Stop.FULL));
        for (var fixture : cases) {
            var check = new Trial(fixture);
            check.execute(body);
            int expected = switch (fixture.expected()) {
                case COMPLETE -> fixture.quantity();
                case IMMATURE -> fixture.crops();
                case FULL -> 0;
                default -> throw new IllegalStateException("unexpected fixture");
            };
            if (check.stop != fixture.expected() || check.delivered != expected || !check.conserves()) {
                return new Failure(check.stop.constraint, Optional.ofNullable(check.last),
                    fixture.quantity() - check.delivered, check.delivered);
            }
        }
        return new Candidate(body, response, cases.size());
    }

    private static void requireQuantity(int quantity) {
        if (quantity < 1 || quantity > 8) throw new IllegalArgumentException("ordered quantity");
    }

    private record Fixture(int quantity, int crops, int actorPrefill, int chestPrefill, int capacity, Stop expected) {}

    private enum Stop {
        END("enough verified fresh deposits before the program ends"), COMPLETE("conserving inventory and transfer"),
        IMMATURE("a mature crop at the permitted source"), FULL("free destination slots"),
        SOURCE("current reach at the authorized source"), DESTINATION("current reach at the authorized destination"),
        OBSERVATION("a current mature-source observation"), DROP("a fresh attributed drop"),
        STOCK("a current inventory reading of attributable wheat"), EFFECTS("at most 32 action attempts"),
        TRAVEL("at most 32 blocks of travel"), INSTRUCTIONS("at most 256 expanded instructions");

        final String constraint;
        Stop(String constraint) { this.constraint = constraint; }
    }

    private enum Location { START, SOURCE, DESTINATION }

    private static final class Trial {
        private final Fixture fixture;
        private int harvested, dropped, collected, delivered, effects, travel, instructions;
        private boolean mature, confirmedStock;
        private Location location = Location.START;
        private Stop stop = Stop.END;
        private Operation last;

        private Trial(Fixture fixture) { this.fixture = fixture; }

        boolean conserves() {
            int actor = fixture.actorPrefill() + collected - delivered;
            int chest = fixture.chestPrefill() + delivered;
            return actor + chest + dropped == fixture.actorPrefill() + fixture.chestPrefill() + harvested
                && delivered <= collected && collected <= harvested && harvested <= fixture.crops()
                && delivered <= fixture.capacity();
        }

        void execute(List<Instruction> body) {
            for (var instruction : body) {
                if (stop != Stop.END) return;
                if (++instructions > MAX_INSTRUCTIONS) {
                    stop = Stop.INSTRUCTIONS;
                    return;
                }
                switch (instruction) {
                    case Operation operation -> apply(operation);
                    case Repeat repeat -> {
                        for (int i = 0; i < fixture.quantity() && stop == Stop.END; i++) execute(repeat.body());
                    }
                    case Guard guard -> {
                        boolean matches = switch (guard.condition()) {
                            case MATURE -> mature;
                            case HOLDING -> confirmedStock;
                            case SPACE -> delivered < fixture.capacity();
                        };
                        if (matches) execute(guard.body());
                    }
                }
            }
        }

        private void apply(Operation operation) {
            last = operation;
            if (operation != Operation.INVENTORY && operation != Operation.OBSERVE && ++effects > MAX_EFFECTS) {
                stop = Stop.EFFECTS;
                return;
            }
            switch (operation) {
                case WALK_SOURCE, WALK_DESTINATION -> {
                    location = operation == Operation.WALK_SOURCE ? Location.SOURCE : Location.DESTINATION;
                    if (++travel > MAX_TRAVEL) stop = Stop.TRAVEL;
                }
                case OBSERVE -> {
                    mature = harvested < fixture.crops();
                    if (!mature) stop = Stop.IMMATURE;
                }
                case HARVEST -> {
                    if (location != Location.SOURCE) stop = Stop.SOURCE;
                    else if (!mature) stop = Stop.OBSERVATION;
                    else {
                        mature = false;
                        harvested++;
                        dropped++;
                    }
                }
                case PICKUP -> {
                    if (location != Location.SOURCE) stop = Stop.SOURCE;
                    else if (dropped == 0) stop = Stop.DROP;
                    else {
                        dropped--;
                        collected++;
                        confirmedStock = false;
                    }
                }
                case INVENTORY -> confirmedStock = collected > delivered;
                case TRANSFER -> {
                    if (location != Location.DESTINATION) stop = Stop.DESTINATION;
                    else if (!confirmedStock) stop = Stop.STOCK;
                    else if (delivered >= fixture.capacity()) stop = Stop.FULL;
                    else {
                        delivered++;
                        confirmedStock = false;
                        if (delivered == fixture.quantity()) stop = Stop.COMPLETE;
                    }
                }
            }
        }
    }
}
