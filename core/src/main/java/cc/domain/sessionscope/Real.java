package cc.domain.sessionscope;
import cc.contract.Types.*;

public final class Real implements Contract {
    public boolean current(Context context,PrincipalSource player){
        return player!=null && !context.preview() && context.epoch()==player.epoch()
            && context.scope().equals(cc.platform.Context.scope(player,Mode.PRODUCTION));
    }
}
