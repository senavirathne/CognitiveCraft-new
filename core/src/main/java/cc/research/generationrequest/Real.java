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
    private static final int MAX_EFFECTS = 32;
    private static final int MAX_TRAVEL = 32;
    private static final List<Operation> SEQUENTIAL_OPERATIONS = Arrays.stream(Operation.values())
        .filter(operation -> operation != Operation.WALK_PICKUP).toList();
    private static final List<List<Operation>> UNIT_CHOICES = choices();

    public byte[] encode(int quantity, Optional<Failure> failure, Format format) {
        if (format == Format.SEQUENTIAL) return encode(quantity, failure);
        if (format == Format.SINGLE_RETURN) return encodeSingleReturn(quantity, failure);
        requireQuantity(quantity);
        String operations = Arrays.stream(Operation.values())
            .map(op -> op.code() + ": " + op.description()).collect(Collectors.joining("\n"));
        String prompt = """
            Create a reusable ordered procedure to harvest and deliver fresh wheat in shared trips.
            The current request is for %d. Actor, source, destination and quantity are bound at use.
            Use version 2 and trip "shared". Declare each operation in body. Use one trip repeat.
            Each trip may bind up to two source places. Use source-in-trip to observe the available places.
            Use held-in-trip to observe and deliver items already attributed to this trip.
            A repeat block uses repeat and do. A condition uses if and then.
            Conditions are mature, source-approach-required, pickup-approach-required, credited-stock-on-trip,
            holding and space. Travel is an explicit operation. Reuse an approach only with current reach.
            Preserve attributable collection separately from inventory readings and destination credit.
            Deposit a confirmed available prefix when the checked body permits it.
            Keep at most 256 expanded instructions, 32 action attempts and 32 blocks of travel.
            Operations and prerequisites:
            %s%s
            """.formatted(quantity, operations, feedback(failure));
        String schema = """
            {"type":"object","additionalProperties":false,"required":["version","trip","body"],
             "properties":{"version":{"type":"integer","enum":[2]},"trip":{"type":"string","enum":["shared"]},
              "body":{"type":"array","minItems":1,"maxItems":1,"items":{
                "type":"object","additionalProperties":false,"required":["repeat","do"],
                "properties":{"repeat":{"type":"string","enum":["trip"]},"do":{"type":"array","minItems":1}}}}}}
            """;
        return packet(prompt, schema);
    }

    private static byte[] encodeSingleReturn(int quantity, Optional<Failure> failure) {
        requireQuantity(quantity);
        String operations = SEQUENTIAL_OPERATIONS.stream()
            .map(op -> op.code() + ": " + op.description()).collect(Collectors.joining("\n"));
        String prompt = """
            Create a reusable ordered procedure to deliver %d fresh wheat using authorized source visits and one return.
            Use version 3, trip "single-return" and a body with two sections.
            The first section repeats "visit", walks to the bound source and repeats "source-in-visit".
            The second section tests "credited-stock-on-route", walks to the destination and repeats "held-on-route".
            A repeat uses repeat and do. A condition uses if and then.
            Use current "mature" and "pickup-contact-confirmed" observations for each source.
            Count only newly attributed wheat. Use "holding" after checking inventory at the destination.
            Use only bound sources, receipt identities and destination. Do not specify your own coordinates or routes.
            Keep at most 256 expanded instructions, 32 action attempts and 32 blocks of travel.
            Operations and prerequisites:
            %s%s
            """.formatted(quantity, operations, feedback(failure));
        String schema = """
            {"type":"object","additionalProperties":false,"required":["version","trip","body"],
             "properties":{"version":{"type":"integer","enum":[3]},"trip":{"type":"string","enum":["single-return"]},
              "body":{"type":"array","minItems":2,"maxItems":2}}}
            """;
        return packet(prompt, schema);
    }

    @Override
    public byte[] encode(int quantity, Optional<Failure> failure) {
        requireQuantity(quantity);
        String operations = SEQUENTIAL_OPERATIONS.stream()
            .map(op -> op.code() + ": " + op.description()).collect(Collectors.joining("\n"));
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
            """.formatted(quantity, operations, feedback(failure));
        return packet(prompt, format());
    }

    private static String feedback(Optional<Failure> failure) {
        return failure.map(item -> "\nThe prior proposal failed at "
            + item.operation().map(Operation::code).orElse("validation") + ". Required: " + item.prerequisite()
            + ". Remaining fresh deliveries: " + item.remaining()
            + ". Upper bound for confirmed fresh deliveries in that attempt: " + item.maximumQuantity() + ".").orElse("");
    }

    private static byte[] packet(String prompt, String schema) {
        String packet = """
            {"model":%s,"stream":false,"format":%s,"keep_alive":"20m",
             "options":{"temperature":0,"seed":17,"num_thread":2,"num_predict":1024},
             "messages":[{"role":"user","content":%s}]}
            """.formatted(quote(LocalModel.TAG), schema, quote(prompt));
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
            case WALK_PICKUP -> throw new IllegalArgumentException("shared-trip operation");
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
                for (var operation : SEQUENTIAL_OPERATIONS) {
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

    public Evaluation check(String response, int quantity, Format format) {
        if (format == Format.SEQUENTIAL) return check(response, quantity);
        requireQuantity(quantity);
        final List<Instruction> body;
        try {
            var validator = new cc.research.irvalidation.Real();
            body = format == Format.SINGLE_RETURN ? validator.validateSingleReturn(response)
                : validator.validateSharedTrip(response);
        } catch (IllegalArgumentException rejected) {
            return new Failure(rejected.getMessage(), Optional.empty(), quantity, 0);
        }
        return check(response, body, fixtures(quantity), format);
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
        return check(response, body, fixtures(quantity), Format.SEQUENTIAL);
    }

    private static List<Fixture> fixtures(int quantity) {
        int other = comparisonQuantity(quantity);
        return List.of(new Fixture(quantity, quantity, 0, 0, quantity + 1, Stop.COMPLETE),
            new Fixture(other, other, 6, 11, other + 2, Stop.COMPLETE),
            new Fixture(quantity, quantity - 1, 5, 8, quantity + 1, Stop.IMMATURE),
            new Fixture(quantity, quantity, 3, 12, 0, Stop.FULL));
    }

    private Evaluation check(String response, List<Instruction> body, List<Fixture> cases, Format format) {
        for (var fixture : cases) {
            var check = new Trial(fixture, format);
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
        return new Candidate(body, response, cases.size(), format);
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
        private final Format format;
        private final boolean shared, singleReturn;
        private int harvested, dropped, collected, delivered, effects, travel;
        private int observed;
        private boolean mature, confirmedStock, contactRequired, confirmedContact;
        private Location location = Location.START;
        private Stop stop = Stop.END;
        private Operation last;

        private Trial(Fixture fixture, Format format) {
            this.fixture = fixture;
            this.format = format;
            shared = format == Format.SHARED_TRIP;
            singleReturn = format == Format.SINGLE_RETURN;
        }

        boolean conserves() {
            int actor = fixture.actorPrefill() + collected - delivered;
            int chest = fixture.chestPrefill() + delivered;
            return actor + chest + dropped == fixture.actorPrefill() + fixture.chestPrefill() + harvested
                && delivered <= collected && collected <= harvested && harvested <= fixture.crops()
                && delivered <= fixture.capacity();
        }

        private List<Integer> visits() {
            var sizes = new ArrayList<Integer>();
            int width = fixture.actorPrefill() == 6 ? 1 : 2;
            for (int left = fixture.quantity(); left > 0; left -= width) sizes.add(Math.min(width, left));
            return sizes;
        }

        void execute(List<Instruction> body) {
            var cursor = switch (format) {
                case SHARED_TRIP -> new OrderedCursor(body, fixture.quantity(), () -> collected - delivered);
                case SINGLE_RETURN -> new OrderedCursor(body, fixture.quantity(), visits(), () -> collected - delivered);
                case SEQUENTIAL -> new OrderedCursor(body, fixture.quantity());
            };
            while (stop == Stop.END) {
                switch (cursor.next()) {
                    case OrderedCursor.Command command -> {
                        apply(command.operation());
                        if (stop == Stop.END) cursor.complete(command);
                    }
                    case OrderedCursor.Condition condition -> cursor.observe(condition, switch (condition.guard().condition()) {
                        case MATURE -> mature;
                        case HOLDING -> confirmedStock;
                        case SPACE -> delivered < fixture.capacity();
                        case SOURCE_APPROACH_REQUIRED -> location != Location.SOURCE;
                        case PICKUP_APPROACH_REQUIRED -> {
                            if (!condition.guard().pickupContactConfirmed()) yield contactRequired;
                            confirmedContact = singleReturn && dropped == 1;
                            yield confirmedContact;
                        }
                        case CREDITED_STOCK_ON_TRIP -> collected > delivered;
                    });
                    case OrderedCursor.Finished finished -> {
                        if (finished == OrderedCursor.Finished.INSTRUCTION_LIMIT) stop = Stop.INSTRUCTIONS;
                        else if ((shared || singleReturn) && observed >= fixture.quantity() && delivered == fixture.crops()
                            && delivered < fixture.quantity()) stop = Stop.IMMATURE;
                        return;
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
                    if (shared && operation == Operation.WALK_SOURCE && !mature) stop = Stop.OBSERVATION;
                    else if ((shared || singleReturn) && operation == Operation.WALK_DESTINATION && collected == delivered) {
                        stop = Stop.STOCK;
                    }
                    else {
                        location = operation == Operation.WALK_SOURCE ? Location.SOURCE : Location.DESTINATION;
                        if (++travel > MAX_TRAVEL) stop = Stop.TRAVEL;
                    }
                }
                case WALK_PICKUP -> {
                    if (location != Location.SOURCE || dropped != 1 || !contactRequired) stop = Stop.DROP;
                    else {
                        contactRequired = false;
                        if (++travel > MAX_TRAVEL) stop = Stop.TRAVEL;
                    }
                }
                case OBSERVE -> {
                    mature = shared || singleReturn ? observed++ < fixture.crops() : harvested < fixture.crops();
                    if (!shared && !singleReturn && !mature) stop = Stop.IMMATURE;
                }
                case HARVEST -> {
                    if (location != Location.SOURCE) stop = Stop.SOURCE;
                    else if (!mature) stop = Stop.OBSERVATION;
                    else {
                        mature = false;
                        confirmedContact = false;
                        harvested++;
                        dropped++;
                        // The positive prefill control also proves that a missing contact walk is detectable.
                        contactRequired = shared && fixture.actorPrefill() == 6 && harvested == 1;
                    }
                }
                case PICKUP -> {
                    if (location != Location.SOURCE) stop = Stop.SOURCE;
                    else if (dropped == 0 || contactRequired || singleReturn && !confirmedContact) stop = Stop.DROP;
                    else {
                        dropped--;
                        confirmedContact = false;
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
