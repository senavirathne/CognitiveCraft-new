package cc.resolver.candidatefacts;
import cc.contract.Lookup.*;
import cc.contract.Types.Context;
import cc.contract.Outcomes.Reason;
import java.util.*;

public interface Contract {
    Reason assess(Context context, Input input);
}
