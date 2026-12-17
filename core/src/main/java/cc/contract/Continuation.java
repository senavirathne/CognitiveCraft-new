package cc.contract;
import cc.contract.Types.*;
public interface Continuation {
    <T> Step<T> pollWork(Context context, Handle<T> handle);
    <T> Step<T> stop(CleanupToken token, Handle<T> handle);
    <T> Step<T> pollCleanup(CleanupToken token, Handle<T> handle);
}
