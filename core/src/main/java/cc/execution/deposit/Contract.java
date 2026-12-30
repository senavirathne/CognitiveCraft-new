package cc.execution.deposit;

import cc.contract.Types.Ack;
import cc.execution.inventoryread.Contract.SlotInfo;
import cc.execution.inventoryread.Contract.Slots;
import cc.execution.inventoryread.Contract.Stock;
import cc.execution.pickup.Contract.Outcome;
import cc.execution.pickup.Contract.Report;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static cc.execution.inventoryread.Contract.DESTINATION_SLOTS;

/** A bounded transfer of the unit established by a native pickup. */
public interface Contract {
    record TransferTicket(Report pickup, UUID operation, long pickupSequence) {
        public TransferTicket {
            Objects.requireNonNull(pickup);
            Objects.requireNonNull(operation);
            var collected = pickup.ticket();
            var origin = collected.origin();
            var harvest = origin.ticket();
            if (pickup.outcome() != Outcome.COLLECTED || pickupSequence < 1 || pickupSequence == Long.MAX_VALUE ||
                operation.equals(harvest.run()) || operation.equals(harvest.trace()) ||
                operation.equals(collected.operation()) ||
                origin.change().orElseThrow().drops().stream().anyMatch(drop -> operation.equals(drop.entity()))) {
                throw new IllegalArgumentException("unbound deposit intent");
            }
        }

        public boolean live(long tick) {
            return tick >= pickup.change().orElseThrow().tick() && pickup.ticket().live(tick);
        }
    }

    record TransferConfirmation(TransferTicket ticket, Ack ack) {
        public TransferConfirmation {
            Objects.requireNonNull(ticket);
            Objects.requireNonNull(ack);
        }

        public boolean confirms(TransferTicket expected) {
            var harvest = expected.pickup().ticket().origin().ticket();
            return ticket.equals(expected) && ack.committed() && ack.sequence() == expected.pickupSequence() + 1 &&
                ack.revision() == 1 && ack.expectedRevision() == 1 && ack.run().equals(harvest.run()) &&
                ack.scope().equals(harvest.scope()) && ack.epoch() == harvest.epoch() &&
                ack.generation() == harvest.generation();
        }
    }

    record TransferChange(TransferTicket ticket, long tick, long revision,
                          Stock actorBefore, Stock actorAfter, Slots chestBefore, Slots chestAfter) {
        public TransferChange {
            Objects.requireNonNull(actorBefore);
            Objects.requireNonNull(actorAfter);
            if (!ticket.live(tick) || revision < ticket.pickup().ticket().origin().change().orElseThrow().revision() ||
                chestBefore.ordered().size() != DESTINATION_SLOTS ||
                chestAfter.ordered().size() != DESTINATION_SLOTS) {
                throw new IllegalArgumentException("unbound deposit observation");
            }
        }

        boolean balanced() {
            var custody = ticket.pickup().change().orElseThrow();
            if (!custody.after().equals(actorBefore) || !custody.before().equals(actorAfter)) return false;
            var item = ticket.pickup().ticket().source().item();
            boolean inserted = false;
            for (int index = 0; index < DESTINATION_SLOTS; index++) {
                var before = chestBefore.ordered().get(index);
                var after = chestAfter.ordered().get(index);
                if (before.equals(after)) continue;
                if (inserted || !insertedUnit(before, after, item)) return false;
                inserted = true;
            }
            return inserted;
        }

        private static boolean insertedUnit(SlotInfo before, SlotInfo after, String item) {
            var source = before.stack();
            var target = after.stack();
            return before.acceptsItem() && after.acceptsItem() &&
                before.stackLimit() == after.stackLimit() && target.count() <= before.stackLimit() &&
                target.count() == source.count() + 1 && target.item().equals(item) &&
                (source.count() == 0 || source.item().equals(item));
        }
    }

    enum TransferOutcome { ARMED, DENIED, TRANSFERRED, UNCERTAIN }

    record TransferReport(TransferTicket ticket, TransferOutcome outcome, Optional<TransferChange> change) {
        public TransferReport {
            Objects.requireNonNull(ticket);
            Objects.requireNonNull(outcome);
            Objects.requireNonNull(change);
            if (change.isPresent() && (!ticket.equals(change.get().ticket()) ||
                outcome == TransferOutcome.ARMED || outcome == TransferOutcome.DENIED)) {
                throw new IllegalArgumentException("unrelated deposit evidence");
            }
            if (outcome == TransferOutcome.TRANSFERRED && change.filter(TransferChange::balanced).isEmpty()) {
                throw new IllegalArgumentException("unproven deposit");
            }
        }

        public TransferReport(TransferTicket ticket, TransferOutcome outcome) {
            this(ticket, outcome, Optional.empty());
        }

        public int delivered() {
            return outcome == TransferOutcome.TRANSFERRED ? 1 : 0;
        }
    }

    /** Retains the live destination and performs one synchronous native interaction. */
    @FunctionalInterface
    interface Destination {
        TransferReport perform(TransferTicket ticket, long tick, BooleanSupplier current);
    }

    TransferReport execute(long tick);
}
