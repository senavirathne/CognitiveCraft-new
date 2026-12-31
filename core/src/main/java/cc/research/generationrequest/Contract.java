package cc.research.generationrequest;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

public interface Contract {
    byte[] encode(int quantity, Optional<Failure> failure);
    Evaluation check(String response, int quantity);

    sealed interface Instruction permits Operation, Repeat, Guard {}
    enum Operation implements Instruction {
        HARVEST("Make fresh wheat at the reached, observed, mature crop."),
        INVENTORY("Observe currently held fresh wheat."),
        OBSERVE("Observe maturity of the next authorized crop."),
        PICKUP("Collect a fresh drop at the reached source."),
        TRANSFER("Deposit one inventoried fresh wheat at the reached destination if it has space."),
        WALK_DESTINATION("Reach the current destination."),
        WALK_SOURCE("Reach the next permitted source cell.");

        private final String description;
        Operation(String description) { this.description = description; }
        String description() { return description; }
        public String code() { return name().toLowerCase(Locale.ROOT); }
    }

    enum Fact { MATURE, HOLDING, SPACE }
    record Repeat(List<Instruction> body) implements Instruction {
        public Repeat { body = List.copyOf(body); }
    }
    record Guard(Fact condition, List<Instruction> body) implements Instruction {
        public Guard { body = List.copyOf(body); }
    }

    sealed interface Evaluation permits Candidate, Failure {}
    record Candidate(List<Instruction> program, String response, int fixtures) implements Evaluation {
        public Candidate { program = List.copyOf(program); }
    }
    record Failure(String prerequisite, Optional<Operation> operation, int remaining, int maximumQuantity)
            implements Evaluation {}
}
