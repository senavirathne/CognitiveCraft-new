package cc.execution.targetlookup;

import cc.contract.Cells;
import cc.contract.Tasks.*;
import java.util.*;

/** Complete, immutable observation of one grant. Non-matching cells expose no block data. */
public interface Contract {
    record Scan(Read request,long revision,double x,double y,double z,Map<Point,Optional<Cells.State>> cells){
        public Scan {
            var grant=request.grant();
            if(revision<0 || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z) ||
                Math.abs(x)>30_000_000 || Math.abs(z)>30_000_000 || Math.abs(y)>2048 ||
                cells.size()!=grant.width()*grant.depth())throw new IllegalArgumentException("incomplete observation");
            cells=Map.copyOf(cells);
            for(var entry:cells.entrySet()){
                if(!Cells.inside(grant,entry.getKey()) ||
                    entry.getValue().filter(s->!s.block().equals(grant.crop())).isPresent())
                    throw new IllegalArgumentException("outside observation");
            }
        }
    }
    Optional<Cells.Sample> select(Read request,Scan scan);
}
