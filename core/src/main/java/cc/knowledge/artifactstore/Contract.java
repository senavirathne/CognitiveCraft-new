package cc.knowledge.artifactstore;
import cc.contract.Lookup.*;
import cc.contract.Types.Context;
import cc.contract.Outcomes.Reason;
import java.util.*;

public interface Contract {
    boolean authorized(Request request);
    long revision();
    Page read(Request request);
}
