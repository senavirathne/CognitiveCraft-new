package cc.resolver.pinchoice;
import cc.contract.Lookup.*;
import cc.contract.Types.Context;
import cc.contract.Outcomes.Reason;
import java.util.*;

public interface Contract {
    Optional<Candidate> select(List<Candidate> alternatives);
}
