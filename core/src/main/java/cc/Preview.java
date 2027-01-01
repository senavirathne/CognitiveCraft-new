package cc;

import cc.contract.Types.*;
import java.util.Objects;

/** Non-authoritative inspection only. No storage, world, model or scheduler is reachable here. */
public final class Preview {
    private Preview() {}

    public enum Operation {
        POLICY("1.1.3", "scopeCitizen"), LANGUAGE("1.2.3", "propose"),
        STUDY("1.5.3", "study"), PLAN("1.6.3", "coordinate"), ACTION("1.7.3", "perform");
        public final String id, method;
        Operation(String id, String method) { this.id = id; this.method = method; }
    }

    /** A child may describe its own input. The caller retains the submitted value. */
    public record Review(String child, String method, Context origin, Object subject, String category) {
        public Review(Operation op, Context now, Object input, String category) {
            this(op.id, op.method, now, input, category);
        }
        public String checked(Operation expected, Context now, Object input) {
            require(expected.id.equals(child) && expected.method.equals(method)
                && now.scope().mode() == Mode.SIMULATION && now.predecessor() != null
                && now.equals(origin) && input != null && input.equals(subject)
                && category != null && !category.isBlank() && category.length() <= 64);
            return category;
        }
    }

    public static void require(boolean condition) {
        if (!condition) throw new IllegalArgumentException("invalid inspection");
    }

    public static Intent dry(Intent request) {
        return new Intent(request.form(), request.operation(), request.key(), request.arguments(), true, request.purpose());
    }

    public static Intent check(Context now, Scoped value, Intent expected) {
        require(value.simulated() && value.intent().simulated() && value.actor() == null && !value.permitted()
            && value.revision() == 0 && value.reply().isEmpty() && value.domain().equals(now.scope().domain())
            && (expected == null || expected.equals(value.intent())));
        return value.intent();
    }

    public static Intent check(Context now, Inventory view, Intent expected) {
        require(view.simulated() && view.pins().isEmpty() && !view.compatible()
            && !view.prerequisites() && view.reply().isEmpty());
        return check(now, view.scope(), expected);
    }

    /**
     * The binding on the legacy Stage reports the result's authority. The
     * coordinator runs in both modes. A registered live call has its own port.
     */
    public abstract static class Parent extends Composition.Immediate {
        private final Component role;
        private final Mode mode;

        protected Parent(Component role, Mode mode) {
            super(role, mode == Mode.SIMULATION ? Binding.SIMULATED : Binding.UNAVAILABLE);
            this.role = role;
            this.mode = Objects.requireNonNull(mode);
        }
        final void verify(Component expected, Mode selected) {
            require(role == expected && mode == selected);
        }
        final Step<?> invoke(Context now, Object input, Intent original) {
            require(mode == now.scope().mode() && now.predecessor() != null && now.run() != null);
            if (mode == Mode.PRODUCTION) {
                require(!now.preview() && original == null);
                if (input instanceof Value value) Composition.requireReal(value);
                return answer(now, null);
            }
            require(original == null || original.simulated());
            return inspect(now, input, original);
        }
        protected abstract Step<?> inspect(Context now, Object input, Intent original);
    }
}
