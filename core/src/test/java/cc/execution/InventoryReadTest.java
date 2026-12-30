package cc.execution;

import cc.contract.Cells;
import cc.contract.Lookup;
import cc.contract.Ports;
import cc.contract.Tasks;
import cc.contract.Types.*;
import cc.execution.inventoryread.Contract.*;
import cc.execution.inventoryread.Real;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import static cc.execution.inventoryread.Contract.ACTOR_SLOTS;
import static cc.execution.inventoryread.Contract.DESTINATION_SLOTS;
import static org.junit.jupiter.api.Assertions.*;

final class InventoryReadTest {
    private static final String WHEAT = "case:wheat";
    private static final SlotInfo EMPTY = new SlotInfo(new Slot("", 0), true, 64);

    private static Slots withFirst(int size, SlotInfo first) {
        var slots = new ArrayList<>(Collections.nCopies(size, EMPTY));
        slots.set(0, first);
        return new Slots(slots);
    }

    @Test
    void equalCapacityCanHideExistingStock() {
        var wheat = withFirst(DESTINATION_SLOTS, new SlotInfo(new Slot(WHEAT, 64), true, 64));
        var stone = withFirst(DESTINATION_SLOTS, new SlotInfo(new Slot("case:stone", 64), true, 64));
        assertEquals(1664, wheat.room(WHEAT));
        assertEquals(wheat.room(WHEAT), stone.room(WHEAT));
        assertEquals(64, wheat.stock(WHEAT));
        assertEquals(0, stone.stock(WHEAT));
        assertNotEquals(wheat, stone);
    }

    @Test
    void aFullChestStillHasKnownStock() {
        var full = new Slots(Collections.nCopies(DESTINATION_SLOTS,
            new SlotInfo(new Slot(WHEAT, 64), true, 64)));
        assertEquals(1728, full.stock(WHEAT));
        assertEquals(0, full.room(WHEAT));
        var restricted = withFirst(ACTOR_SLOTS, new SlotInfo(new Slot(WHEAT, 5), false, 64));
        assertEquals(5, restricted.stock(WHEAT));
        assertEquals(7 * 64, restricted.room(WHEAT));
    }

    @Test
    void theCurrentClaimMustOwnTheReturnedView() {
        var ticket = ticket("READ inventory");
        var read = new Real();
        var original = view(ticket);
        assertEquals(original, read.read(ticket, world(ignored -> Optional.of(original)), () -> true).orElseThrow());

        var differentTicket = new Ticket(ticket.claim(), ticket.read());
        assertTrue(read.read(ticket, world(ignored -> Optional.of(view(differentTicket))), () -> true).isEmpty());

        var authorized = new AtomicBoolean(true);
        assertTrue(read.read(ticket, world(ignored -> {
            authorized.set(false);
            return Optional.of(original);
        }), authorized::get).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> ticket("READ target"));
    }

    private static View view(Ticket ticket) {
        return new View(ticket, 8, withFirst(ACTOR_SLOTS, EMPTY), withFirst(DESTINATION_SLOTS, EMPTY));
    }

    private static Ports.World world(Function<Ticket, Optional<View>> read) {
        return new Ports.World() {
            @Override
            public Optional<Reference> inventory(Ticket ticket) {
                return Optional.of(() -> read.apply(ticket));
            }

            @Override
            public Optional<UUID> read(Ports.Query query) {
                throw new AssertionError("unrelated read");
            }

            @Override
            public Step<UUID> apply(Ports.Permit permit, UUID intent) {
                throw new AssertionError("physical effect");
            }
        };
    }

    private static Ticket ticket(String instruction) {
        var scope = new Scope(id(1), id(2), id(3), Mode.PRODUCTION);
        var budget = new Budget(0, 400, 120);
        var domain = new Context(scope, 1, id(4), 1, 400, budget, 1, id(5), 8, false);
        var grant = new Tasks.Grant(scope.world(), scope.principal(), id(6), "case:world",
            "case:inventory", "case:crop", WHEAT, "field", new Tasks.Point(1, 2, 3), 1, 1,
            "chest", new Tasks.Point(4, 2, 3));
        var input = new Intent(Form.COMMAND, "teach", grant.key(),
            Map.of("quantity", "1", "source", "field", "destination", "chest"), false);
        var read = new Tasks.Read(domain,
            new PrincipalSource(scope.world(), scope.principal(), 1, Host.SERVER), input, grant);
        var stage = new Stage(Component.Domain, Binding.REAL, 1, "command", id(7), id(5), id(8), 2, 8, false);
        var body = new Lookup.Body(grant.key(), 1, 1, instruction, List.of());
        var program = new Cells.Program(Cells.digest(body), List.of(body));
        var plan = new Cells.Plan(new Lookup.Request(read, stage), program, 0, domain.run(), true);
        var context = new Context(scope, 1, domain.run(), 1, 400, budget, 4, id(9), 8, false);
        return new Ticket(new Cells.Claim(plan, context), read);
    }

    private static UUID id(long value) {
        return new UUID(4, value);
    }
}
