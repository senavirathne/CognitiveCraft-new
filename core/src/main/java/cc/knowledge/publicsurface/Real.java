package cc.knowledge.publicsurface;
import cc.contract.Types.*;

public final class Real implements Contract {
    public CommandReply read(Purpose purpose){
        if(purpose==Action.CATALOG)return new CommandReply(Answer.CATALOG);
        // This release has no registered inference provider. A query never starts one.
        if(purpose==Action.INFERENCE)return new CommandReply(Answer.INFERENCE_UNAVAILABLE);
        throw new IllegalArgumentException("private lookup");
    }
}
