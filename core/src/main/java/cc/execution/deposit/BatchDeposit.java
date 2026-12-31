package cc.execution.deposit;

import cc.contract.Cells;
import cc.contract.LearnedExecution;
import cc.contract.Tasks;
import cc.contract.Types.Ack;
import cc.execution.deposit.Contract.TransferChange;
import cc.execution.deposit.Contract.TransferOutcome;
import cc.execution.deposit.Contract.TransferTicket;
import cc.execution.inventoryread.Contract.Stock;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** A verified batch keeps the exact independently collected units through separate debits. */
public final class BatchDeposit {
    private final LearnedExecution execution;
    private final LinkedHashMap<UUID, Credit> held = new LinkedHashMap<>();
    private final Set<UUID> identities = new HashSet<>();
    private final Set<Tasks.Point> sources = new HashSet<>();
    private Stock stock;
    private long revision = -1;
    private long observed;
    private long sequence;
    private Ticket pending;
    private int delivered;
    private boolean stopped;

    private record Credit(cc.execution.pickup.Contract.Report pickup, long sequence) {}

    public BatchDeposit(LearnedExecution execution) {
        this.execution = Objects.requireNonNull(execution);
        var request = execution.request();
        identities.addAll(List.of(request.run(), request.trace(), execution.lease(), execution.proof()));
        observed = execution.observed();
        sequence = execution.position();
    }

    public int held() { return held.size(); }
    public int delivered() { return delivered; }

    public boolean permitsPickup(cc.execution.pickup.Contract.Report pickup, long at) {
        if (stopped || pending != null || at <= sequence || at == Long.MAX_VALUE || pickup.held() != 1
            || held.size() + delivered >= execution.request().quantity()) return false;
        var ticket = pickup.ticket();
        var harvest = ticket.origin();
        var origin = harvest.ticket();
        var sampled = harvest.change().orElseThrow();
        var change = pickup.change().orElseThrow();
        var cell = origin.grant().first();
        return sameSource(origin) && !sources.contains(cell) && !identities.contains(ticket.operation())
            && sampled.drops().stream().noneMatch(drop -> identities.contains(drop.entity()))
            && sampled.tick() >= observed && change.tick() < execution.workEnd() && sampled.revision() >= revision
            && (stock == null || LearnedDeposit.sameItemStock(stock, change.before(), origin.grant().item()));
    }

    public void picked(cc.execution.pickup.Contract.Report pickup, long at) {
        if (!permitsPickup(pickup, at)) throw new IllegalArgumentException("unverified batch pickup");
        var ticket = pickup.ticket();
        var harvest = ticket.origin();
        var sampled = harvest.change().orElseThrow();
        var change = pickup.change().orElseThrow();
        sources.add(harvest.ticket().grant().first());
        sampled.drops().forEach(drop -> identities.add(drop.entity()));
        identities.add(ticket.operation());
        held.put(ticket.operation(), new Credit(pickup, at));
        stock = change.after();
        revision = sampled.revision();
        observed = change.tick();
        sequence = at;
    }

    private boolean sameSource(cc.execution.harvest.Contract.Ticket origin) {
        var request = execution.request();
        var scope = request.grant();
        var cell = origin.grant();
        var scoped = new Tasks.Grant(scope.world(), scope.principal(), scope.actor(), scope.dimension(),
            scope.key(), scope.crop(), scope.item(), scope.source(), cell.first(), 1, 1,
            scope.destination(), scope.target());
        return cell.equals(scoped) && Cells.inside(scope, cell.first()) && origin.scope().equals(request.scope())
            && origin.run().equals(request.run()) && origin.trace().equals(request.trace())
            && origin.epoch() == request.epoch() && origin.generation() == request.generation()
            && origin.deadline() == execution.executionWindow().cutoff();
    }

    public boolean corroborates(Stock current, long nativeRevision, long tick) {
        return !stopped && pending == null && !held.isEmpty() && tick >= observed && tick < execution.workEnd()
            && nativeRevision >= revision && LearnedDeposit.sameItemStock(stock, current, execution.request().grant().item());
    }

    public Optional<Ticket> pending() { return Optional.ofNullable(pending); }

    public Optional<Ticket> arm(Stock current, long nativeRevision, long tick, long at, UUID operation) {
        if (identities.contains(operation) || at <= sequence || at == Long.MAX_VALUE
            || !corroborates(current, nativeRevision, tick)) return Optional.empty();
        var oldest = held.firstEntry().getValue();
        var transfer = new TransferTicket(oldest.pickup(), operation, oldest.sequence());
        pending = new Ticket(transfer, current, nativeRevision, tick, at);
        identities.add(operation);
        sequence = at;
        observed = tick;
        revision = nativeRevision;
        return Optional.of(pending);
    }

    public void resolved(Report result) {
        if (pending == null || !pending.equals(result.ticket())) {
            throw new IllegalArgumentException("unrelated batch deposit");
        }
        if (result.outcome() == TransferOutcome.TRANSFERRED) {
            var change = result.change().orElseThrow();
            held.remove(pending.transfer().pickup().ticket().operation());
            delivered++;
            stock = change.actorAfter();
            observed = change.tick();
            revision = change.revision();
        } else {
            stopped = true;
        }
        pending = null;
    }

    public record Ticket(TransferTicket transfer, Stock stock, long revision, long observed, long sequence) {
        public Ticket {
            Objects.requireNonNull(transfer);
            Objects.requireNonNull(stock);
            var pickup = transfer.pickup().ticket();
            var harvest = pickup.origin();
            if (!transfer.live(observed) || !stock.actor().equals(harvest.ticket().grant().actor())
                || revision < harvest.change().orElseThrow().revision() || sequence <= transfer.pickupSequence()
                || sequence == Long.MAX_VALUE) {
                throw new IllegalArgumentException("unbound batch stock witness");
            }
        }

        public boolean live(long tick) { return tick >= observed && transfer.live(tick); }

        public boolean keepsCredit(Stock current) {
            return LearnedDeposit.sameItemStock(stock, current, transfer.pickup().ticket().source().item());
        }
    }

    /** A batch debit has its own action ordinal. A receipt or the v1 adjacent ack cannot authorize it. */
    public record Confirmation(Ticket ticket, Ack acknowledgement) {
        public Confirmation {
            Objects.requireNonNull(ticket);
            Objects.requireNonNull(acknowledgement);
        }

        public boolean confirms(Ticket expected) {
            var origin = expected.transfer().pickup().ticket().origin().ticket();
            return ticket.equals(expected) && acknowledgement.committed() && acknowledgement.sequence() == expected.sequence()
                && acknowledgement.revision() == 1 && acknowledgement.expectedRevision() == 1
                && acknowledgement.run().equals(origin.run()) && acknowledgement.scope().equals(origin.scope())
                && acknowledgement.epoch() == origin.epoch() && acknowledgement.generation() == origin.generation();
        }
    }

    public record Report(Ticket ticket, TransferOutcome outcome, Optional<TransferChange> change) {
        public Report {
            Objects.requireNonNull(ticket);
            Objects.requireNonNull(outcome);
            Objects.requireNonNull(change);
            if (outcome == TransferOutcome.ARMED || change.filter(sample ->
                outcome == TransferOutcome.DENIED || !ticket.transfer().equals(sample.ticket())
                    || !ticket.live(sample.tick()) || sample.revision() < ticket.revision()).isPresent()
                || outcome == TransferOutcome.TRANSFERRED && change.filter(sample ->
                    LearnedDeposit.balanced(ticket.transfer(), sample, ticket::keepsCredit)).isEmpty()) {
                throw new IllegalArgumentException("unverified batch debit");
            }
        }

        public Report(Ticket ticket, TransferOutcome outcome) { this(ticket, outcome, Optional.empty()); }
    }

    @FunctionalInterface
    public interface Destination {
        Report perform(Ticket ticket, long tick, BooleanSupplier current);
    }

    public static Report execute(Ticket ticket, Confirmation confirmation, Destination destination,
                                 long tick, BooleanSupplier current) {
        if (!ticket.live(tick) || !confirmation.confirms(ticket) || !current.getAsBoolean()) {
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
