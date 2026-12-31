package cc.research.generationrequest;

import cc.research.generationrequest.Contract.Guard;
import cc.research.generationrequest.Contract.Instruction;
import cc.research.generationrequest.Contract.Operation;
import cc.research.generationrequest.Contract.Repeat;
import cc.research.generationrequest.Contract.TripRepeat;
import cc.research.generationrequest.Contract.TripBound;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.function.IntSupplier;

/** Evaluates the submitted control flow while leaving each operation to its current caller. */
public final class OrderedCursor {
    private static final int MAX_INSTRUCTIONS = 256;

    public sealed interface Node permits Command, Condition, Finished {}
    public record Command(int ordinal, Operation operation) implements Node {}
    public record Condition(int ordinal, Guard guard) implements Node {}
    public enum Finished implements Node { END, INSTRUCTION_LIMIT }

    private final int quantity;
    private final IntSupplier heldOnTrip;
    private final Deque<Frame> frames = new ArrayDeque<>();
    private Node current;
    private int ordinal;

    public OrderedCursor(List<Instruction> body, int quantity) {
        this(body, quantity, null);
    }

    /** A shared-trip caller counts only custody already confirmed on the current trip. */
    public OrderedCursor(List<Instruction> body, int quantity, IntSupplier heldOnTrip) {
        if (quantity < 1 || quantity > 8) throw new IllegalArgumentException("ordered quantity");
        this.quantity = quantity;
        this.heldOnTrip = heldOnTrip;
        frames.push(new Frame(List.copyOf(body), 1));
    }

    /** The exact same node stays current until the caller confirms its outcome. */
    public Node next() {
        if (current != null) return current;
        while (!frames.isEmpty()) {
            var frame = frames.peek();
            if (frame.position == frame.body.size()) {
                if (--frame.remaining == 0) frames.pop();
                else {
                    frame.position = 0;
                    frame.iteration++;
                }
                continue;
            }
            if (ordinal == MAX_INSTRUCTIONS) {
                current = Finished.INSTRUCTION_LIMIT;
                return current;
            }
            var instruction = frame.body.get(frame.position++);
            ordinal++;
            switch (instruction) {
                case Repeat repeat -> frames.push(new Frame(repeat.body(), quantity));
                case TripRepeat repeat -> repeatOnTrip(repeat);
                case Guard guard -> current = new Condition(ordinal, guard);
                case Operation operation -> current = new Command(ordinal, operation);
            }
            if (current != null) return current;
        }
        current = Finished.END;
        return current;
    }

    private void repeatOnTrip(TripRepeat repeat) {
        if (heldOnTrip == null) throw new IllegalStateException("shared trip outside its authorized format");
        var trip = frames.stream().filter(frame -> frame.trip).findFirst();
        if (repeat.bound() == TripBound.TRIP) {
            if (trip.isPresent()) throw new IllegalStateException("nested shared trip");
            frames.push(new Frame(repeat.body(), Math.ceilDiv(quantity, 2), true));
            return;
        }
        int capacity = Math.min(2, quantity - 2 * trip.orElseThrow().iteration);
        int count = repeat.bound() == TripBound.SOURCE_IN_TRIP ? capacity : heldOnTrip.getAsInt();
        if (count < 0 || count > capacity) throw new IllegalStateException("custody outside the current trip");
        if (count > 0) frames.push(new Frame(repeat.body(), count));
    }

    public void complete(Command command) {
        consume(command);
    }

    public void observe(Condition condition, boolean holds) {
        consume(condition);
        if (holds) frames.push(new Frame(condition.guard().body(), 1));
    }

    private void consume(Node node) {
        if (node == null || node != current) throw new IllegalArgumentException("current ordered instruction required");
        current = null;
    }

    private static final class Frame {
        final List<Instruction> body;
        final boolean trip;
        int remaining;
        int position;
        int iteration;

        Frame(List<Instruction> body, int remaining) {
            this(body, remaining, false);
        }

        Frame(List<Instruction> body, int remaining, boolean trip) {
            this.body = body;
            this.remaining = remaining;
            this.trip = trip;
        }
    }
}
