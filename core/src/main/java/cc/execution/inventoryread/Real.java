package cc.execution.inventoryread;

import cc.contract.Ports.World;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/** Dispatches a scoped native read and checks the existing pickup gain rule. */
public final class Real implements Contract {
    @Override
    public Optional<View> read(Ticket ticket, World world, BooleanSupplier authorized) {
        if (!authorized.getAsBoolean()) return Optional.empty();
        return world.inventory(ticket).filter(bound -> authorized.getAsBoolean())
            .flatMap(Reference::recheck)
            .filter(view -> view.ticket() == ticket && authorized.getAsBoolean());
    }

    @Override
    public int gained(Stock before,Stock after,String item){return Contract.gain(before,after,item);}
}
