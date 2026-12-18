package cc.platform;
import java.util.concurrent.*;

public final class StorageWorker implements AutoCloseable {
    private final ThreadPoolExecutor executor=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(96),Thread.ofPlatform().name("cc-store").factory());
    public <T> CompletableFuture<T> enqueue(Callable<T> job) {
        var result=new CompletableFuture<T>();
        try {
            executor.execute(()->{
                try{result.complete(job.call());}
                catch(Exception e){result.completeExceptionally(e);}
            });
        }catch(RejectedExecutionException e){result.completeExceptionally(e);}
        return result;
    }
    public void close(){executor.shutdown();}
}
