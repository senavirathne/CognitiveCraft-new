package cc.research.generationrequest;

import cc.research.generationrequest.Contract.Guard;
import cc.research.generationrequest.Contract.Instruction;
import cc.research.generationrequest.Contract.Operation;
import cc.research.generationrequest.Contract.Repeat;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

/** Evaluates the submitted control flow while leaving each operation to its current caller. */
public final class OrderedCursor {
    private static final int MAX_INSTRUCTIONS = 256;

    public sealed interface Node permits Command, Condition, Finished {}
    public record Command(int ordinal, Operation operation) implements Node {}
    public record Condition(int ordinal, Guard guard) implements Node {}
    public enum Finished implements Node { END, INSTRUCTION_LIMIT }

    private final int quantity;
    private final Deque<Frame> frames = new ArrayDeque<>();
    private Node current;
    private int ordinal;

    public OrderedCursor(List<Instruction> body, int quantity) {
        if (quantity < 1 || quantity > 8) throw new IllegalArgumentException("ordered quantity");
        this.quantity = quantity;
        frames.push(new Frame(List.copyOf(body), 1));
    }

    /** The exact same node stays current until the caller confirms its outcome. */
    public Node next() {
        if (current != null) return current;
        while (!frames.isEmpty()) {
            var frame = frames.peek();
            if (frame.position == frame.body.size()) {
                if (--frame.remaining == 0) frames.pop();
                else frame.position = 0;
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
                case Guard guard -> current = new Condition(ordinal, guard);
                case Operation operation -> current = new Command(ordinal, operation);
            }
            if (current != null) return current;
        }
        current = Finished.END;
        return current;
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
        int remaining;
        int position;

        Frame(List<Instruction> body, int remaining) {
            this.body = body;
            this.remaining = remaining;
        }
    }
}
