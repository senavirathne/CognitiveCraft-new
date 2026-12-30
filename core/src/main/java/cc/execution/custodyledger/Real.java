package cc.execution.custodyledger;

import cc.contract.Outcomes.Certainty;
import cc.contract.Outcomes.Effects;
import cc.execution.pickup.Contract.Change;
import cc.execution.pickup.Contract.Outcome;
import cc.execution.pickup.Contract.Report;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Derive the actor's receipt from a synchronous native observation. Keep mismatches for recovery. */
public final class Real implements Contract {
    public Report observe(Change change){
        var ticket=change.ticket();
        int units=new cc.execution.inventoryread.Real().gained(change.before(),change.after(),ticket.source().item());
        return new Report(ticket,units==1 && Contract.balanced(change)?Outcome.COLLECTED:Outcome.UNCERTAIN,
            Optional.of(change));
    }

    @Override
    public Effects completion(Demand demand, List<DepositReceipt> prefix) {
        var distinct = new LinkedHashSet<>(List.copyOf(prefix));
        if (distinct.size() > demand.quantity()) throw new IllegalArgumentException("excess deposit receipts");
        var identities = new LinkedHashSet<UUID>();
        long previousDeposit = 0;
        for (var receipt : distinct) {
            var pickup = receipt.pickup().ticket();
            var harvest = pickup.origin();
            if (!demand.request().equals(harvest.ticket()) || receipt.pickupSequence() <= previousDeposit) {
                throw new IllegalArgumentException("deposit receipt order or request");
            }
            for (var drop : harvest.change().orElseThrow().drops()) retain(identities, drop.entity());
            retain(identities, pickup.operation());
            retain(identities, receipt.operation());
            previousDeposit = receipt.pickupSequence() + 1;
        }
        int confirmed = distinct.size();
        var certainty = confirmed == 0 ? Certainty.UNTOUCHED : Certainty.PARTIAL;
        return new Effects(certainty, confirmed, demand.quantity() - confirmed, List.copyOf(identities));
    }

    private static void retain(Set<UUID> identities, UUID id) {
        if (!identities.add(id)) throw new IllegalArgumentException("conflicting deposit receipt");
    }
}
