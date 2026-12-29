package cc.resolver.pinchoice;
import cc.contract.Lookup.Candidate;
import cc.contract.Outcomes.Reason;
import java.util.*;

public final class Real implements Contract {
    public Optional<Candidate> select(List<Candidate> alternatives){
        return alternatives.stream().filter(c->c.reason()==Reason.NONE).min(Comparator.comparing(Candidate::pin));
    }
}
