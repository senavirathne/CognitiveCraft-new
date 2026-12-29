package cc.knowledge.exactlookup;
import cc.contract.Lookup.*;
import cc.contract.Types.Context;
import cc.contract.Outcomes.Reason;
import java.util.*;

public interface Contract {
    Page lookup(Request request, cc.knowledge.artifactstore.Contract source);
}
