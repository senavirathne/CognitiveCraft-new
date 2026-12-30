package cc.research.irvalidation;
import cc.contract.Cells;
import cc.contract.Types.*;
import java.util.*;

public interface Contract {
    Cells.Program validate(String key,String pin,List<String> instructions);
}
