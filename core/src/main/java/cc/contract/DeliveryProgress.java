package cc.contract;

import cc.contract.Lookup.Body;
import cc.contract.Tasks.Grant;
import cc.contract.Tasks.Point;
import cc.contract.Types.Binding;
import cc.contract.Types.Component;
import cc.contract.Types.Mode;
import cc.contract.Types.Stage;
import cc.contract.Types.Scope;
import cc.execution.deposit.Contract.TransferReport;
import cc.execution.deposit.Contract.TransferTicket;
import cc.execution.harvest.Contract.Ticket;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Verified receipts and ordered reservations of the same bounded delivery. */
public record DeliveryProgress(Demand demand, Optional<TransferReport> first, Optional<Continuation> following,
                               Optional<Later> later, List<Stage> route) {
    public DeliveryProgress(Demand demand, Optional<TransferReport> first, Optional<Continuation> following,
                            Optional<Later> later) {
        this(demand, first, following, later, List.of());
    }

    public DeliveryProgress(Demand demand, Optional<TransferReport> first, Optional<Continuation> following) {
        this(demand, first, following, Optional.empty());
    }

    public DeliveryProgress {
        Objects.requireNonNull(demand);
        Objects.requireNonNull(first);
        Objects.requireNonNull(following);
        Objects.requireNonNull(later);
        route = List.copyOf(route);
        if (!route.isEmpty()) validateRoute(demand, route);
        if (first.isPresent()) {
            var report = first.get();
            if (report.delivered() != 1 || !demand.firstTicket().equals(report.ticket().pickup().ticket().origin().ticket()))
                throw new IllegalArgumentException("unbound first delivery");
        }
        if (following.isPresent()) {
            var reservation = following.get();
            if (first.isEmpty() || !demand.equals(reservation.demand())
                    || !Cells.inside(demand.grant(), reservation.source())
                    || demand.grant().first().equals(reservation.source())
                    || reservation.operation().equals(demand.run()) || reservation.operation().equals(demand.trace()))
                throw new IllegalArgumentException("unbound later source");
        }
        if (later.isPresent()) {
            var leg = later.get();
            if (following.filter(leg.reservation()::equals).isEmpty() ||
                leg.pickup().origin().change().orElseThrow().tick() <= first.orElseThrow().change().orElseThrow().tick())
                throw new IllegalArgumentException("unbound later harvest");
        }
    }

    private static void validateRoute(Demand demand,List<Stage> route) {
        var owners = List.of(Component.Domain, Component.Knowledge, Component.Resolver, Component.Research,
            Component.Execution);
        if (route.size() != owners.size()) throw new IllegalArgumentException("incomplete live delivery route");
        var previous = demand.trace();
        var seen = new HashSet<UUID>();
        seen.add(previous);
        long elapsed = 0;
        for (int position = 0; position < owners.size(); position++) {
            var stage = route.get(position);
            if (stage.owner() != owners.get(position) || stage.binding() != Binding.REAL ||
                stage.sequence() != position + 1 || stage.version() != 2 || stage.previewOnly() ||
                !"command".equals(stage.code()) || stage.evidence() == null || stage.output() == null ||
                !previous.equals(stage.predecessor()) || !seen.add(stage.output()) ||
                stage.ticks() < elapsed || stage.ticks() >= 280)
                throw new IllegalArgumentException("unbound live delivery route");
            previous = stage.output();
            elapsed = stage.ticks();
        }
    }

    public int confirmed() {
        return (first.isPresent() ? 1 : 0) + (later.flatMap(Later::receipt).isPresent() ? 1 : 0);
    }

    public int remaining(){return demand.quantity()-confirmed();}

    public int sequence() {
        if (later.isPresent()) {
            var leg = later.get();
            return leg.receipt().isPresent() ? 6 : leg.deposit().isPresent() ? 5 : 4;
        }
        return following.isPresent() ? 3 : 1 + confirmed();
    }

    public record Demand(Scope scope, UUID run, UUID trace, long epoch, long generation, long deadline,
                         Grant grant, String pin, int quantity) {
        public Demand {
            Objects.requireNonNull(scope);
            Objects.requireNonNull(run);
            Objects.requireNonNull(trace);
            Objects.requireNonNull(grant);
            var body = new Body(grant.key(), 1, 1, "REPEAT quantity", List.of(Cells.Program.depositPin(grant.key())));
            if (scope.mode() != Mode.PRODUCTION || !scope.world().equals(grant.world())
                    || !scope.principal().equals(grant.principal()) || epoch < 0 || generation < 1 || deadline < 400
                    || quantity < 2 || quantity > 8 || quantity > grant.width()*grant.depth()
                    || Cells.inside(grant, grant.target()) || !Cells.digest(body).equals(pin))
                throw new IllegalArgumentException("unbound delivery demand");
        }

        public Ticket firstTicket(){return ticketAt(grant.first());}

        private Ticket ticketAt(Point point) {
            if (!Cells.inside(grant, point)) throw new IllegalArgumentException("source outside delivery patch");
            var source = new Grant(grant.world(), grant.principal(), grant.actor(), grant.dimension(), grant.key(),
                grant.crop(), grant.item(), grant.source(), point, 1, 1, grant.destination(), grant.target());
            return new Ticket(scope, run, trace, epoch, generation, deadline, source, Cells.Program.depositPin(grant.key()));
        }
    }

    /** A durable source reservation. Native eligibility is checked on the effect turn. */
    public record Continuation(Demand demand, Point source, UUID operation) {
        public Continuation {
            Objects.requireNonNull(demand);
            Objects.requireNonNull(source);
            Objects.requireNonNull(operation);
        }

        public Ticket ticket(){return demand.ticketAt(source);}
    }

    /** A measured harvest authorizes a pickup arm, then verified custody precedes the exact transfer. */
    public record Later(Continuation reservation, cc.execution.pickup.Contract.Ticket pickup,
                        Optional<TransferTicket> deposit, Optional<TransferReport> receipt) {
        public Later {
            Objects.requireNonNull(reservation);
            Objects.requireNonNull(pickup);
            Objects.requireNonNull(deposit);
            Objects.requireNonNull(receipt);
            if (!reservation.ticket().equals(pickup.origin().ticket()) ||
                deposit.filter(arm -> !arm.pickup().ticket().equals(pickup) || arm.pickupSequence() != 4).isPresent() ||
                receipt.filter(done -> done.delivered() != 1 || deposit.filter(done.ticket()::equals).isEmpty()).isPresent())
                throw new IllegalArgumentException("unbound later custody");
        }
    }

    /** The original clock gives physical observations and settlement distinct positions. */
    public record LiveBoundary(long observedTick, long settledTick) {
        public LiveBoundary {
            if (observedTick < 0 || settledTick < observedTick)
                throw new IllegalArgumentException("invalid live delivery time");
        }
    }

    /** Private terminal facts derived from a verified prefix. Historic closures have no live boundary. */
    public record Recovered(UUID actor, long deadline, int requested, int confirmed, List<UUID> receipts,
                            Optional<LiveBoundary> live, boolean learnedRecovery) {
        public Recovered(UUID actor, long deadline, int requested, int confirmed, List<UUID> receipts,
                         Optional<LiveBoundary> live) {
            this(actor, deadline, requested, confirmed, receipts, live, false);
        }
        public Recovered(UUID actor,long deadline,int requested,int confirmed,List<UUID> receipts) {
            this(actor, deadline, requested, confirmed, receipts, Optional.empty());
        }
        public Recovered {
            Objects.requireNonNull(actor);
            receipts = List.copyOf(receipts);
            Objects.requireNonNull(live);
            if (live.filter(time -> time.observedTick() < deadline - 400 || time.observedTick() >= deadline - 120 ||
                    time.settledTick() > deadline).isPresent())
                throw new IllegalArgumentException("live settlement outside the original window");
            // The original cold format remains limited to multi-unit deliveries.
            if (learnedRecovery && live.isPresent())
                throw new IllegalArgumentException("a recovered learned delivery has no live clock");
            int minimumRequested = live.isPresent() || learnedRecovery ? 1 : 2;
            if (deadline < 400 || requested < minimumRequested || requested > 8 || confirmed < 0 || confirmed > requested ||
                receipts.size() < confirmed || new HashSet<>(receipts).size() != receipts.size())
                throw new IllegalArgumentException("invalid recovered delivery");
        }

        public int remaining(){return requested-confirmed;}
    }

}
