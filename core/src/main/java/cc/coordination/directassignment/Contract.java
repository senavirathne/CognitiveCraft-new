package cc.coordination.directassignment;
import cc.contract.Cells;
import cc.contract.Types.*;
import java.util.*;

public interface Contract {
    Optional<Cells.Claim> claim(Cells.Plan plan,Context now);
    boolean held(Cells.Claim claim);
    boolean release(Cells.Claim claim);
}
