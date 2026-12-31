package cc.research.generationrequest;

import cc.research.providers.LocalModel;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/** Prompt and conserving checks for the bounded, portable wheat vocabulary. */
public final class Real implements Contract {
    private static final int MAX_INSTRUCTIONS = 256;
    private static final int MAX_EFFECTS = 32;
    private static final int MAX_TRAVEL = 32;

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
            Return one JSON object with integer version 1 and an instruction array body.
            Use an operation name, {"repeat":"quantity","do":[...]}, or {"if":"mature|holding|space","then":[...]}.
            Choose one predicate, or use a repeat to work through the currently bound quantity.
            Preserve at most 4 nesting levels, 256 expanded instructions, 32 action attempts and 32 blocks of travel.
            Operations and prerequisites:
            %s%s
            """.formatted(quantity, operations, feedback);
        String packet = """
            {"model":%s,"stream":false,"format":"json","keep_alive":"20m",
             "options":{"temperature":0,"seed":17,"num_thread":2,"num_predict":1024},
             "messages":[{"role":"user","content":%s}]}
            """.formatted(quote(LocalModel.TAG), quote(prompt));
        return packet.getBytes(StandardCharsets.UTF_8);
    }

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
            return new Failure("a finite version 1 instruction body", Optional.empty(), quantity, 0);
        }
        int other = quantity == 2 ? 3 : 2;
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
