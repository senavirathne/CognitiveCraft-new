package cc.execution.irinterpreter;
import cc.contract.Cells;
import cc.contract.Types.*;
import java.util.*;

public interface Contract {
    Step<Optional<Cells.Proof>> execute(Context now,Cells.Claim claim,cc.contract.Ports.World world);
    Step<Optional<cc.execution.inventoryread.Contract.View>> readInventory(
        Context now, Cells.Claim claim, cc.contract.Ports.World world);
}
