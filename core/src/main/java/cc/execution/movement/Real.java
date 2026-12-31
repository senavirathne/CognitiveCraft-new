package cc.execution.movement;

import java.util.Optional;

/** The original source-only movement route keeps its ticket, receipt and clock. */
public final class Real implements Contract {
    private final Motion<Report> motion;

    public Real(Ticket ticket, Navigator navigator, int attempts, double spent) {
        motion = new Motion<>(ticket.grant().first(), ticket.deadline() - 400, ticket.deadline() - 120,
            ticket.deadline() - 100, navigator, attempts, spent,
            (outcome, samples, work, stopped) -> new Report(ticket, outcome, samples, work, stopped));
    }

    @Override public Optional<Report> advance(long tick, boolean authorized) {
        return motion.advance(tick, authorized);
    }

    @Override public Optional<Report> requestStop(long tick) {
        return motion.requestStop(tick);
    }

    @Override public Optional<Outcome> stopping() {
        return motion.stopping();
    }

    @Override public Report cancel(long tick) {
        return motion.cancel(tick);
    }
}
