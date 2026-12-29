package cc.resolver.routedecision;
import cc.contract.Lookup.*;
import cc.contract.Types.Context;
import cc.contract.Outcomes.Reason;
import java.util.*;

public interface Contract {
    Decision decide(Input input, Reason limit, Optional<Candidate> choice);
}
