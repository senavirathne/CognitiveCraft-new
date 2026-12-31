package cc;

import cc.research.providers.LocalModel;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;

/** The registered host transport for the pinned local model. */
final class FabricModelTransport implements LocalModel.Transport {
    private static final URI LOOPBACK = URI.create("http://127.0.0.1:11434/");
    private static final Duration CALL_LIMIT = Duration.ofMinutes(10);
    private final HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofSeconds(5)).proxy(new ProxySelector() {
            @Override public List<Proxy> select(URI target) { return List.of(Proxy.NO_PROXY); }
            @Override public void connectFailed(URI target, SocketAddress address, IOException failure) {}
        }).build();

    @Override
    public CompletableFuture<LocalModel.WireResponse> exchange(LocalModel.Resource resource, byte[] input) {
        var request = switch (resource) {
            case TAGS -> HttpRequest.newBuilder(LOOPBACK.resolve("api/tags")).timeout(CALL_LIMIT).GET().build();
            case CHAT -> HttpRequest.newBuilder(LOOPBACK.resolve("api/chat")).timeout(CALL_LIMIT)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(input)).build();
        };
        int maximum = resource == LocalModel.Resource.TAGS ? 65_536 : 32_768;
        var exchange = client.sendAsync(request, info -> new HttpResponse.BodySubscriber<byte[]>() {
            private final ByteArrayOutputStream body = new ByteArrayOutputStream();
            private final CompletableFuture<byte[]> result = new CompletableFuture<>();
            private Flow.Subscription subscription;

            @Override public CompletableFuture<byte[]> getBody() { return result; }

            @Override public void onSubscribe(Flow.Subscription next) {
                subscription = next;
                next.request(1);
            }

            @Override public void onNext(List<ByteBuffer> buffers) {
                for (var buffer : buffers) {
                    if (buffer.remaining() > maximum - body.size()) {
                        subscription.cancel();
                        result.completeExceptionally(new IOException("oversized model exchange"));
                        return;
                    }
                    byte[] part = new byte[buffer.remaining()];
                    buffer.get(part);
                    body.writeBytes(part);
                }
                subscription.request(1);
            }

            @Override public void onError(Throwable failure) { result.completeExceptionally(failure); }
            @Override public void onComplete() { result.complete(body.toByteArray()); }
        });
        var result = new CompletableFuture<LocalModel.WireResponse>();
        result.whenComplete((reply, error) -> {
            if (result.isCancelled()) exchange.cancel(true);
        });
        exchange.whenComplete((reply, error) -> {
            if (error != null) result.completeExceptionally(error);
            else result.complete(new LocalModel.WireResponse(reply.statusCode(), reply.body()));
        });
        return result;
    }
}
