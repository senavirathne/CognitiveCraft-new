package cc.knowledge.inventoryfence;
import cc.contract.Lookup.*;
import cc.contract.Types.Context;
import cc.contract.Outcomes.Reason;
import java.util.*;

public interface Contract {
    View inspect(Context context, Request request, Page page, long currentRevision);
}
