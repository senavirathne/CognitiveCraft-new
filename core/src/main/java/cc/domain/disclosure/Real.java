package cc.domain.disclosure;
import cc.contract.Types.*;

public final class Real implements Contract {
    public boolean metadata(Purpose purpose){
        return purpose==Action.CATALOG || purpose==Action.INFERENCE;
    }
}
