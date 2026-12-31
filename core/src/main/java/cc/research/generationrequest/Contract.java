package cc.research.generationrequest;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

public interface Contract {
    byte[] encode(int quantity, Optional<Failure> failure);
    Evaluation check(String response, int quantity);

    enum Format { SEQUENTIAL, SHARED_TRIP, SINGLE_RETURN }

    sealed interface Instruction permits Operation, Repeat, TripRepeat, Guard {}
    enum Operation implements Instruction {
        HARVEST("Make fresh wheat at the reached, observed, mature crop."),
        INVENTORY("Observe currently held fresh wheat."),
        OBSERVE("Observe maturity of the next authorized crop."),
        PICKUP("Collect a fresh drop at the reached source."),
        TRANSFER("Deposit one inventoried fresh wheat at the reached destination if it has space."),
        WALK_DESTINATION("Reach the current destination."),
        WALK_SOURCE("Reach the next permitted source cell."),
        WALK_PICKUP("Reach the current attributed drop if it is outside contact.");

        private final String description;
        Operation(String description) { this.description = description; }
        String description() { return description; }
        public String code() { return name().toLowerCase(Locale.ROOT); }
    }

    enum Fact {
        MATURE, HOLDING, SPACE, SOURCE_APPROACH_REQUIRED, PICKUP_APPROACH_REQUIRED, CREDITED_STOCK_ON_TRIP;

        public String code() { return name().toLowerCase(Locale.ROOT).replace('_', '-'); }
    }

    enum TripBound {
        TRIP, SOURCE_IN_TRIP, HELD_IN_TRIP, VISIT, SOURCE_IN_VISIT, HELD_ON_ROUTE;

        public String code() { return name().toLowerCase(Locale.ROOT).replace('_', '-'); }
    }
    record TripRepeat(TripBound bound, List<Instruction> body) implements Instruction {
        public TripRepeat { body = List.copyOf(body); }
    }
    record Repeat(List<Instruction> body) implements Instruction {
        public Repeat { body = List.copyOf(body); }
    }
    record Guard(Fact condition, List<Instruction> body, boolean pickupContactConfirmed) implements Instruction {
        public Guard(Fact condition, List<Instruction> body) {
            this(condition, body, false);
        }

        public Guard {
            body = List.copyOf(body);
            if (pickupContactConfirmed && condition != Fact.PICKUP_APPROACH_REQUIRED) {
                throw new IllegalArgumentException("confirmed contact guard requires pickup contact");
            }
        }
    }

    sealed interface Evaluation permits Candidate, Failure {}
    record Candidate(List<Instruction> program, String response, int fixtures, Format format) implements Evaluation {
        public Candidate(List<Instruction> program, String response, int fixtures) {
            this(program, response, fixtures, Format.SEQUENTIAL);
        }

        public Candidate { program = List.copyOf(program); }
    }
    record Failure(String prerequisite, Optional<Operation> operation, int remaining, int maximumQuantity)
            implements Evaluation {}
}
