package cc.execution.deposit;

import cc.execution.deposit.Contract.TransferOutcome;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/** A confirmed intent enables one live attempt and a single reported outcome. */
public final class Real implements Contract {
    private final TransferTicket ticket;
    private final TransferConfirmation confirmation;
    private final Destination destination;
    private final BooleanSupplier current;
    private TransferReport result;

    public Real(TransferTicket ticket, TransferConfirmation confirmation, Destination destination,
                BooleanSupplier current) {
        this.ticket = Objects.requireNonNull(ticket);
        this.confirmation = Objects.requireNonNull(confirmation);
        this.destination = Objects.requireNonNull(destination);
        this.current = Objects.requireNonNull(current);
    }

    @Override
    public TransferReport execute(long tick) {
        if (result != null) return result;
        if (!ticket.live(tick) || !confirmation.confirms(ticket) || !current.getAsBoolean()) {
            result = new TransferReport(ticket, TransferOutcome.DENIED);
            return result;
        }
        result = new TransferReport(ticket, TransferOutcome.UNCERTAIN);
        try {
            var observed = destination.perform(ticket, tick, current);
            if (observed == null || !ticket.equals(observed.ticket()) || observed.outcome() == TransferOutcome.ARMED ||
                observed.change().filter(change -> change.tick() != tick).isPresent()) return result;
            result = observed.outcome() == TransferOutcome.DENIED || current.getAsBoolean()
                ? observed : new TransferReport(ticket, TransferOutcome.UNCERTAIN, observed.change());
        } catch (RuntimeException unconfirmed) {
            return result;
        }
        return result;
    }
}
