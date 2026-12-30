package cc.execution.targetlookup;

import cc.contract.Cells;
import cc.contract.Tasks.*;
import java.util.*;

/** Choose only from the matching registry states in this exact turn. */
public final class Real implements Contract {
    private static double distance(Scan scan,Point p){
        double dx=p.x()+.5-scan.x(),dy=p.y()+.5-scan.y(),dz=p.z()+.5-scan.z();
        return dx*dx+dy*dy+dz*dz;
    }
    public Optional<Cells.Sample> select(Read request,Scan scan){
        if(scan.request()!=request)return Optional.empty();
        var order=Comparator.<Point>comparingDouble(p->distance(scan,p))
            .thenComparingInt(Point::x).thenComparingInt(Point::y).thenComparingInt(Point::z);
        return scan.cells().keySet().stream().filter(p->scan.cells().get(p).isPresent())
            .min(order).map(p->new Cells.Sample(request,scan.revision(),request.grant().dimension(),
                p,scan.cells().get(p).orElseThrow(),true));
    }
}
