package cc.execution.deposit;

import cc.contract.Tasks.Point;
import cc.execution.deposit.Contract.TransferChange;
import cc.execution.deposit.Contract.TransferConfirmation;
import cc.execution.deposit.Contract.TransferOutcome;
import cc.execution.deposit.Contract.TransferTicket;
import cc.execution.inventoryread.Contract.Slot;
import cc.execution.inventoryread.Contract.Slots;
import cc.execution.inventoryread.Contract.Stock;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** A learned transfer conserves the verified unit and observes the complete current stock. */
public final class LearnedDeposit {
    private LearnedDeposit() {}

    public static boolean inReach(Point chest, double x, double y, double z) {
        double dx = x - (chest.x() + .5);
        double dy = y - (chest.y() + .5);
        double dz = z - (chest.z() + .5);
        return dx * dx + dy * dy + dz * dz <= 1.25 * 1.25;
    }

    public record Witness(cc.execution.pickup.Contract.Report pickup, Stock stock, long revision, long observed) {
        public Witness {
            if (!preservesCredit(pickup, stock)
                || observed < pickup.change().orElseThrow().tick()
                || !pickup.ticket().live(observed)
                || revision < pickup.ticket().origin().change().orElseThrow().revision()) {
                throw new IllegalArgumentException("unverified current custody");
            }
        }
    }

    public record Ticket(TransferTicket transfer, Witness witness) {
        public Ticket {
            if (!transfer.pickup().equals(witness.pickup())) {
                throw new IllegalArgumentException("unrelated inventory witness");
            }
        }

        public boolean live(long tick) { return tick >= witness.observed() && transfer.live(tick); }

        public boolean keepsCredit(Stock stock) { return preservesCredit(witness.pickup(), stock); }
    }

    public static boolean preservesCredit(cc.execution.pickup.Contract.Report pickup, Stock stock) {
        if (pickup.held() != 1) return false;
        var saved = pickup.change().orElseThrow().after();
        return sameItemStock(saved, stock, pickup.ticket().source().item());
    }

    static boolean sameItemStock(Stock saved, Stock stock, String item) {
        if (!saved.actor().equals(stock.actor()) || saved.slots().size() != stock.slots().size()) return false;
        for (int i = 0; i < saved.slots().size(); i++) {
            var before = saved.slots().get(i);
            var now = stock.slots().get(i);
            if ((before.item().equals(item) || now.item().equals(item)) && !before.equals(now)) return false;
        }
        return true;
    }

    private static int creditedSlot(TransferTicket ticket) {
        var pickup = ticket.pickup().change().orElseThrow();
        for (int i = 0; i < pickup.before().slots().size(); i++) {
            if (!pickup.before().slots().get(i).equals(pickup.after().slots().get(i))) return i;
        }
        throw new IllegalArgumentException("missing credited slot");
    }

    public record Report(Ticket ticket, TransferOutcome outcome, Optional<TransferChange> change) {
        public Report {
            Objects.requireNonNull(ticket);
            Objects.requireNonNull(outcome);
            Objects.requireNonNull(change);
            if (outcome == TransferOutcome.ARMED || change.filter(measured ->
                outcome == TransferOutcome.DENIED || !ticket.transfer().equals(measured.ticket())
                    || !ticket.live(measured.tick()) || measured.revision() < ticket.witness().revision()).isPresent()
                || outcome == TransferOutcome.TRANSFERRED && change.filter(measured ->
                    balanced(ticket.transfer(), measured, ticket::keepsCredit)).isEmpty()) {
                throw new IllegalArgumentException("unverified learned transfer");
            }
        }

        public Report(Ticket ticket, TransferOutcome outcome) { this(ticket, outcome, Optional.empty()); }
    }

    static boolean balanced(TransferTicket ticket, TransferChange change, Predicate<Stock> keepsCredit) {
        var before = change.actorBefore();
        var after = change.actorAfter();
        if (!keepsCredit.test(before) || !after.actor().equals(before.actor())
            || after.slots().size() != before.slots().size()) return false;
        int credited = creditedSlot(ticket);
        for (int i = 0; i < before.slots().size(); i++) {
            var start = before.slots().get(i);
            var expected = start;
            if (i == credited) expected = start.count() == 1 ? new Slot("", 0) : new Slot(start.item(), start.count() - 1);
            if (!expected.equals(after.slots().get(i))) return false;
        }
        return insertsOne(change.chestBefore(), change.chestAfter(), ticket.pickup().ticket().source().item());
    }

    private static boolean insertsOne(Slots before, Slots after, String item) {
        boolean inserted = false;
        for (int i = 0; i < before.ordered().size(); i++) {
            var start = before.ordered().get(i);
            var end = after.ordered().get(i);
            if (start.equals(end)) continue;
            var prior = start.stack();
            var next = end.stack();
            if (inserted || !start.acceptsItem() || !end.acceptsItem() || start.stackLimit() != end.stackLimit()
                || next.count() > start.stackLimit() || next.count() != prior.count() + 1
                || !next.item().equals(item) || prior.count() > 0 && !prior.item().equals(item)) return false;
            inserted = true;
        }
        return inserted;
    }

    @FunctionalInterface
    public interface Destination {
        Report perform(Ticket ticket, long tick, BooleanSupplier current);
    }

    public static Report execute(Ticket ticket, TransferConfirmation confirmation, Destination destination,
                                 long tick, BooleanSupplier current) {
        if (!ticket.live(tick) || !confirmation.confirms(ticket.transfer()) || !current.getAsBoolean()) {
            return new Report(ticket, TransferOutcome.DENIED);
        }
        var uncertain = new Report(ticket, TransferOutcome.UNCERTAIN);
        try {
            var measured = destination.perform(ticket, tick, current);
            if (measured == null || !ticket.equals(measured.ticket())
                || measured.change().filter(value -> value.tick() != tick).isPresent()) return uncertain;
            return measured.outcome() == TransferOutcome.DENIED || current.getAsBoolean()
                ? measured : new Report(ticket, TransferOutcome.UNCERTAIN, measured.change());
        } catch (RuntimeException unconfirmed) {
            return uncertain;
        }
    }
}
