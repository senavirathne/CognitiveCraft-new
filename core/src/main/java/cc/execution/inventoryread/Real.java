package cc.execution.inventoryread;

/** Only the requested default stack may increase. Any unrelated change invalidates this observation. */
public final class Real implements Contract {
    public int gained(Stock before,Stock after,String item){return Contract.gain(before,after,item);}
}
