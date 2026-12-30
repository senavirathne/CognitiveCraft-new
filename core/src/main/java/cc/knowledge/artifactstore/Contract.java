package cc.knowledge.artifactstore;
import cc.contract.Lookup.*;
import cc.contract.Types.Context;
import cc.contract.Outcomes.Reason;
import java.util.*;

public interface Contract {
    default Optional<cc.contract.Cells.Result> method(Request request){return Optional.empty();}
    boolean authorized(Request request);
    long revision();
    Page read(Request request);
}
