package cc.adapter;

import cc.contract.Cells;
import cc.contract.Outcomes.Certainty;
import cc.contract.Types.Answer;
import cc.contract.Types.Component;
import cc.contract.Types.Phase;
import cc.contract.Types.Snapshot;
import cc.contract.Types.Status;
import cc.execution.deposit.Contract.TransferChange;
import cc.execution.deposit.Contract.TransferOutcome;
import cc.execution.deposit.Contract.TransferReport;
import cc.execution.deposit.Contract.TransferTicket;
import cc.execution.deposit.LearnedDeposit;
import cc.execution.inventoryread.Contract.Slot;
import cc.execution.inventoryread.Contract.SlotInfo;
import cc.execution.inventoryread.Contract.Slots;
import cc.execution.inventoryread.Contract.Stock;
import cc.execution.pickup.Contract.Report;
import cc.platform.Lifecycle;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Optional;

import static cc.execution.inventoryread.Contract.ACTOR_SLOTS;
import static cc.execution.inventoryread.Contract.DESTINATION_SLOTS;

/** The versioned deposit extension retains the exact pickup evidence. */
final class DepositCodec {
    private DepositCodec() {}

    static boolean answers(Answer answer) {
        return answer == Answer.DEPOSITED || answer == Answer.DEPOSIT_REFUSED;
    }

    static TransferTicket ticket(Status status) {
        return status.deposit().map(TransferReport::ticket).orElse(null);
    }

    static Status bind(Status base, Status saved) {
        return saved.deposit().map(report -> Lifecycle.attach(base, report))
            .orElseGet(() -> PickupCodec.bind(base, saved));
    }

    static void write(DataOutputStream out, TransferReport report) throws IOException {
        write(out, report.ticket(), report.outcome(), report.change());
    }

    static void write(DataOutputStream out, LearnedDeposit.Report report) throws IOException {
        write(out, report.ticket().transfer(), report.outcome(), report.change());
    }

    private static void write(DataOutputStream out, TransferTicket ticket, TransferOutcome outcome,
                              Optional<TransferChange> measured) throws IOException {
        FileStore.uuid(out, ticket.operation());
        out.writeLong(ticket.pickupSequence());
        out.writeUTF(outcome.name());
        out.writeBoolean(measured.isPresent());
        if (measured.isEmpty()) return;
        var change = measured.orElseThrow();
        out.writeLong(change.tick());
        out.writeLong(change.revision());
        writeActor(out, change.actorBefore());
        writeActor(out, change.actorAfter());
        writeChest(out, change.chestBefore());
        writeChest(out, change.chestAfter());
    }

    static TransferReport read(DataInputStream in, Report pickup) throws IOException {
        if (pickup == null) throw new IOException("deposit without pickup evidence");
        var ticket = new TransferTicket(pickup, FileStore.uuid(in), in.readLong());
        var outcome = TransferOutcome.valueOf(in.readUTF());
        return new TransferReport(ticket, outcome, readChange(in, ticket));
    }

    static LearnedDeposit.Report read(DataInputStream in, LearnedDeposit.Witness witness) throws IOException {
        var transfer = new TransferTicket(witness.pickup(), FileStore.uuid(in), in.readLong());
        var ticket = new LearnedDeposit.Ticket(transfer, witness);
        var outcome = TransferOutcome.valueOf(in.readUTF());
        return new LearnedDeposit.Report(ticket, outcome, readChange(in, transfer));
    }

    private static Optional<TransferChange> readChange(DataInputStream in, TransferTicket ticket) throws IOException {
        if (!in.readBoolean()) return Optional.empty();
        return Optional.of(new TransferChange(ticket, in.readLong(), in.readLong(),
            readActor(in), readActor(in), readChest(in), readChest(in)));
    }

    private static void writeSlot(DataOutputStream out, Slot slot) throws IOException {
        out.writeUTF(slot.item());
        out.writeInt(slot.count());
    }

    private static Slot readSlot(DataInputStream in) throws IOException {
        return new Slot(in.readUTF(), in.readInt());
    }

    private static void writeActor(DataOutputStream out, Stock stock) throws IOException {
        if (stock.slots().size() != ACTOR_SLOTS) throw new IOException("deposit actor inventory shape");
        FileStore.uuid(out, stock.actor());
        for (var slot : stock.slots()) writeSlot(out, slot);
    }

    private static Stock readActor(DataInputStream in) throws IOException {
        var actor = FileStore.uuid(in);
        var slots = new ArrayList<Slot>(ACTOR_SLOTS);
        for (int i = 0; i < ACTOR_SLOTS; i++) slots.add(readSlot(in));
        return new Stock(actor, slots);
    }

    private static void writeChest(DataOutputStream out, Slots slots) throws IOException {
        for (var slot : slots.ordered()) {
            writeSlot(out, slot.stack());
            out.writeBoolean(slot.acceptsItem());
            out.writeInt(slot.stackLimit());
        }
    }

    private static Slots readChest(DataInputStream in) throws IOException {
        var slots = new ArrayList<SlotInfo>(DESTINATION_SLOTS);
        for (int i = 0; i < DESTINATION_SLOTS; i++)
            slots.add(new SlotInfo(readSlot(in), in.readBoolean(), in.readInt()));
        return new Slots(slots);
    }

    static void validate(Snapshot row) throws IOException {
        var status = row.status();
        var report = status.deposit().orElseThrow();
        var pickup = report.ticket().pickup();
        var harvest = pickup.ticket().origin().ticket();
        boolean original = row.epoch() == harvest.epoch() && row.generation() == harvest.generation();
        if (!row.scope().equals(harvest.scope()) || !status.run().equals(harvest.run()) ||
            !status.trace().equals(harvest.trace()) || row.epoch() < harvest.epoch() ||
            row.generation() < harvest.generation() || Lifecycle.refused(status) ||
            report.ticket().pickupSequence() != 1 || !Cells.Program.depositPin(harvest.grant().key()).equals(harvest.pin()))
            throw new IOException("unbound deposit");

        if (report.outcome() == TransferOutcome.ARMED) {
            if (!original || row.revision() != 1 || status.phase() != Phase.PENDING ||
                status.remaining() != 400 || !status.stages().isEmpty() || status.reply().isPresent() ||
                status.terminal().isPresent()) throw new IOException("deposit intent");
            return;
        }
        if (row.revision() != 2 || status.phase() != Phase.CLOSED || status.terminal().isEmpty())
            throw new IOException("deposit terminal");
        var terminal = status.terminal().orElseThrow();
        if (report.outcome() == TransferOutcome.UNCERTAIN) {
            if (status.reply().isPresent() || !status.stages().isEmpty() || status.remaining() != 0 ||
                terminal.effects().certainty() != Certainty.UNCERTAIN) throw new IOException("deposit uncertainty");
            return;
        }

        long collected = pickup.change().orElseThrow().tick();
        long harvested = pickup.ticket().origin().change().orElseThrow().tick();
        if (!original || status.remaining() <= 120 || status.remaining() > harvest.deadline() - collected ||
            status.stages().size() != 5 || status.stages().get(3).owner() != Component.Research ||
            status.stages().getLast().ticks() != harvested - (harvest.deadline() - 400) ||
            status.reply().orElseThrow().answer() != (report.delivered() == 1 ? Answer.DEPOSITED : Answer.DEPOSIT_REFUSED) ||
            report.delivered() == 1 && harvest.deadline() - status.remaining() != report.change().orElseThrow().tick())
            throw new IOException("deposit result");
    }
}
