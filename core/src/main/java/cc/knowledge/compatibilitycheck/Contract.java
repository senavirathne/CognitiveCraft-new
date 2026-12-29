package cc.knowledge.compatibilitycheck;
import cc.contract.Lookup.*;
import cc.contract.Types.Context;
import cc.contract.Outcomes.Reason;
import java.util.*;

public interface Contract {
    Candidate check(Entry entry, Page page);
}
