package cc.knowledge;
import cc.contract.Types.*;
import java.util.List;
import java.util.Optional;

public final class Real extends cc.Composition.Immediate implements Knowledge {
    private final cc.knowledge.publicsurface.Contract surface=new cc.knowledge.publicsurface.Real();
    public Real(){super(Component.Knowledge,Binding.REAL);}
    public Step<Inventory> lookup(Context context,Scoped input){
        cc.Composition.requireReal(input);
        if(context.preview() || context.scope().mode()!=Mode.PRODUCTION ||
                !context.scope().domain().equals(input.domain()) || input.permitted() ||
                input.actor()!=null || input.reply().isPresent())throw new IllegalArgumentException("metadata scope");
        var reply=surface.read(input.intent().purpose());
        return answer(context,new Inventory(input,false,"public",List.of(),false,false,false,Optional.of(reply)));
    }
    public Step<Publication> publish(Context context,Assessment input){
        throw new UnsupportedOperationException("read-only surface");
    }
}
