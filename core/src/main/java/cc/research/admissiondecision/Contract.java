package cc.research.admissiondecision;
import cc.contract.Cells;
import cc.contract.Types.*;
import java.util.*;

public interface Contract {
    Optional<Cells.Result> assess(Context now,Cells.Proof proof);
}
