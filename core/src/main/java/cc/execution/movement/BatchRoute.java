package cc.execution.movement;

import cc.contract.Learning;
import cc.contract.Tasks;
import cc.contract.Types.Mode;
import cc.contract.Tasks.Point;
import cc.execution.targetlookup.Contract.Scan;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;

/** Compiles a batch route from separately observed native facts and bounded movement estimates. */
public final class BatchRoute {
    private static final int MAX_ACTIONS = 32;
    private static final int MAX_INSTRUCTIONS = 256;
    private static final double MAX_TRAVEL = 32;

    private BatchRoute() {}

    public record Evidence(Scan field, int actorSpace, List<Learned.Target> sources) {
        public Evidence {
            Objects.requireNonNull(field);
            if (actorSpace < 0) throw new IllegalArgumentException("native actor space");
            sources = List.copyOf(sources);
        }
    }

    public record Leg(Optional<Learned.Target> from, Learned.Target to) {
        public Leg {
            Objects.requireNonNull(from);
            Objects.requireNonNull(to);
        }
    }

    public record MotionEstimate(int ticks, double travel) {
        public MotionEstimate {
            if (ticks < 1 || ticks > 60 || !Double.isFinite(travel) || travel < 0) {
                throw new IllegalArgumentException("bounded motion estimate");
            }
        }
    }

    public record EffectEstimate(int perUnitTicks, int betweenArmTicks) {
        public EffectEstimate {
            if (perUnitTicks < 1 || perUnitTicks > Learning.ORDINARY_TICKS
                || betweenArmTicks < 0 || betweenArmTicks > Learning.ORDINARY_TICKS) {
                throw new IllegalArgumentException("bounded effect estimate");
            }
        }
    }

    public record Plan(List<Learned.Target> sources, Learned.Target destination, int units,
                       int effectAttempts, int expandedInstructions, long estimatedActiveTicks, double estimatedTravel) {
        public Plan {
            sources = List.copyOf(sources);
            Objects.requireNonNull(destination);
        }
    }

    public enum Status { PLANNED, CLEAN_SHORTFALL, UNVERIFIED, INSUFFICIENT_SPACE, INFEASIBLE }
    public record Assessment(Status status, Optional<Plan> plan) {}

    private record Stop(Learned.Target target, int cells) {}
    private record State(int cells, int last) {}

    private record Route(int cells, List<Learned.Target> targets, int last, int ticks, double travel,
                         long insertionOrder) {
        private int walks() { return targets.size(); }
        private boolean dominates(Route other) {
            return ticks <= other.ticks && travel <= other.travel && walks() <= other.walks();
        }
        private Optional<Learned.Target> from() {
            return targets.isEmpty() ? Optional.empty() : Optional.of(targets.getLast());
        }
    }

    private record Budget(int units, long elapsed, long cutoff, int reserves, long reserveTicks, double reserveTravel,
                          EffectEstimate effects) {
        private Optional<Plan> complete(Route path, Learned.Target target, MotionEstimate finalLeg) {
            int moves = path.walks() + 1 + reserves;
            int attempts = units * 3 + moves;
            int instructions = units * 5 + moves;
            long duration = (long) path.ticks() + finalLeg.ticks() + reserveTicks
                + (long) units * effects.perUnitTicks() + (long) (attempts - 1) * effects.betweenArmTicks();
            double travel = path.travel() + finalLeg.travel() + reserveTravel;
            if (attempts > MAX_ACTIONS || instructions > MAX_INSTRUCTIONS || elapsed + duration >= cutoff
                || travel > MAX_TRAVEL) return Optional.empty();
            return Optional.of(new Plan(path.targets(), target, units, attempts, instructions, elapsed + duration, travel));
        }

        private boolean canVisit(Route current, MotionEstimate leg) {
            int minimumAttempts = units * 3 + current.walks() + 2 + reserves;
            long minimumTime = elapsed + current.ticks() + leg.ticks() + 1 + reserveTicks
                + (long) units * effects.perUnitTicks() + (long) (minimumAttempts - 1) * effects.betweenArmTicks();
            return minimumAttempts <= MAX_ACTIONS && minimumTime < cutoff
                && current.travel() + leg.travel() + reserveTravel <= MAX_TRAVEL;
        }
    }

    private static final Comparator<Point> CELL_ORDER = Comparator.comparingInt(Point::x)
        .thenComparingInt(Point::y).thenComparingInt(Point::z);

    public static List<Point> selectedCells(Scan scan) {
        return scan.cells().entrySet().stream().filter(entry -> entry.getValue().isPresent())
            .map(Map.Entry::getKey).sorted(Comparator.comparingDouble((Point point) ->
                square(point.x() + .5 - scan.x()) + square(point.y() + .5 - scan.y()) + square(point.z() + .5 - scan.z()))
                .thenComparing(CELL_ORDER)).limit(scan.request().quantity()).toList();
    }

    private static double square(double value) { return value * value; }

    public static Assessment check(Evidence nativeEvidence, Scan witness, Tasks.Facts destinationFacts,
                                   Learned.Target destination, Map<Leg, MotionEstimate> estimates,
                                   List<MotionEstimate> reservedContacts, EffectEstimate effectEstimate) {
        var observed = nativeEvidence.field();
        var read = observed.request();
        var context = read.context();
        var budget = context.budget();
        if (observed == witness || !observed.equals(witness) || witness.request() != read
            || destinationFacts.request() != read || destinationFacts.revision() != observed.revision()
            || destination.purpose() != Learned.Purpose.DESTINATION || !destination.belongsTo(read.grant())
            || destination.revision() != observed.revision() || context.scope().mode() != Mode.PRODUCTION
            || budget.reserve() != Learning.SETTLEMENT_RESERVE
            || budget.start() < 0 || budget.deadline() - budget.start() > Learning.ORDINARY_TICKS
            || destinationFacts.mature() != observed.cells().values().stream().filter(Optional::isPresent).count()) {
            return result(Status.UNVERIFIED);
        }
        var cells = selectedCells(observed);
        if (cells.isEmpty()) return result(Status.CLEAN_SHORTFALL);
        if (Math.min(nativeEvidence.actorSpace(), destinationFacts.space()) < cells.size()) {
            return result(Status.INSUFFICIENT_SPACE);
        }
        var candidates = checkedStops(nativeEvidence.sources(), observed, cells);
        long elapsed = context.tick() - budget.start();
        long cutoff = budget.deadline() - budget.start() - budget.reserve();
        if (reservedContacts.size() > MAX_ACTIONS) return result(Status.INFEASIBLE);
        var reserve = List.copyOf(reservedContacts);
        var forecast = new Budget(cells.size(), elapsed, cutoff, reserve.size(),
            reserve.stream().mapToLong(MotionEstimate::ticks).sum(),
            reserve.stream().mapToDouble(MotionEstimate::travel).sum(), effectEstimate);
        var best = search(candidates, destination, Map.copyOf(estimates), forecast);
        return best.map(plan -> new Assessment(cells.size() < read.quantity() ? Status.CLEAN_SHORTFALL : Status.PLANNED,
            Optional.of(plan))).orElseGet(() -> result(Status.INFEASIBLE));
    }

    private static Assessment result(Status status) { return new Assessment(status, Optional.empty()); }

    private static List<Stop> checkedStops(List<Learned.Target> targets, Scan scan, List<Point> chosen) {
        Comparator<Learned.Target> order = Comparator.comparing(Learned.Target::approach, CELL_ORDER)
            .thenComparing(source -> source.adjacentCrop().map(Learned.AdjacentCrop::point).orElse(source.approach()), CELL_ORDER);
        var result = new ArrayList<Stop>();
        for (var target : targets.stream().distinct().sorted(order).toList()) {
            int first = chosen.indexOf(target.approach());
            if (first < 0 || target.purpose() != Learned.Purpose.SOURCE || target.revision() != scan.revision()
                || !target.belongsTo(scan.request().grant()) || !target.crop().equals(scan.cells().get(target.approach()))) {
                continue;
            }
            int mask = 1 << first;
            if (target.adjacentCrop().isPresent()) {
                var other = target.adjacentCrop().orElseThrow();
                int second = chosen.indexOf(other.point());
                if (second < 0 || !Optional.of(other.state()).equals(scan.cells().get(other.point()))) continue;
                mask |= 1 << second;
            }
            result.add(new Stop(target, mask));
        }
        return List.copyOf(result);
    }

    private static Optional<Plan> search(List<Stop> candidates, Learned.Target destination, Map<Leg, MotionEstimate> estimates,
                                        Budget limits) {
        var order = Comparator.comparingInt(Route::ticks).thenComparingDouble(Route::travel)
            .thenComparingInt(Route::walks).thenComparingLong(Route::insertionOrder);
        var waiting = new PriorityQueue<>(order);
        waiting.add(new Route(0, List.of(), -1, 0, 0, 0));
        long next = 1;
        var seen = new HashMap<State, List<Route>>();
        var planRank = Comparator.comparingLong(Plan::estimatedActiveTicks).thenComparingDouble(Plan::estimatedTravel)
            .thenComparingInt(Plan::effectAttempts);
        Plan best = null;
        while (!waiting.isEmpty()) {
            var route = waiting.remove();
            var state = new State(route.cells(), route.last());
            var prior = seen.computeIfAbsent(state, unused -> new ArrayList<>());
            if (prior.stream().anyMatch(path -> path.dominates(route))) continue;
            prior.removeIf(route::dominates);
            prior.add(route);

            var from = route.from();
            if (Integer.bitCount(route.cells()) == limits.units()) {
                var home = estimates.get(new Leg(from, destination));
                if (home != null) {
                    var finished = limits.complete(route, destination, home).orElse(null);
                    if (finished != null && (best == null || planRank.compare(finished, best) < 0)) best = finished;
                }
                continue;
            }
            for (int index = 0; index < candidates.size(); index++) {
                var candidate = candidates.get(index);
                if ((route.cells() & candidate.cells()) != 0) continue;
                var leg = estimates.get(new Leg(from, candidate.target()));
                if (leg == null || !limits.canVisit(route, leg)) continue;
                var visits = new ArrayList<>(route.targets());
                visits.add(candidate.target());
                waiting.add(new Route(route.cells() | candidate.cells(), List.copyOf(visits), index,
                    route.ticks() + leg.ticks(), route.travel() + leg.travel(), next++));
            }
        }
        return Optional.ofNullable(best);
    }
}
