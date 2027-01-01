package cc.research.providers;

import cc.contract.Learning;
import cc.contract.Types.Ack;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;

/** The explicitly selected Level 2 model. A slot never grants gameplay authority. */
public final class LocalModel {
    public static final String TAG = "qwen3:4b-instruct-2507-q4_K_M";
    public static final String DIGEST = "0edcdef34593eac1aa2be9c7d06c432dcf81945adca5eca2f27662c18f168ba0";
    public enum Resource { TAGS, CHAT }

    public interface Transport {
        CompletableFuture<WireResponse> exchange(Resource resource, byte[] input);
    }

    public record WireResponse(int status, byte[] body) {
        public WireResponse { body = body.clone(); }
        @Override public byte[] body() { return body.clone(); }
    }

    public enum State { ANSWERED, UNAVAILABLE, CANCELLED, STOP_UNCONFIRMED }
    public record Reply(State state, String content) {
        public int bytes() { return content.getBytes(StandardCharsets.UTF_8).length; }
    }

    public static final class Slot {
        private final UUID attempt;
        private final UUID proof = UUID.randomUUID();
        private boolean released;
        private boolean running;
        private boolean uncertain;
        private int calls;
        private CompletableFuture<WireResponse> exchange;

        private Slot(UUID attempt) { this.attempt = attempt; }

        public UUID proof() { return proof; }
    }

    private Slot active;
    private Slot queued;
    private final Transport transport;

    private LocalModel(Transport transport) {
        this.transport = Objects.requireNonNull(transport);
    }

    public static Optional<LocalModel> configured(String selected, Supplier<Transport> adapter) {
        return TAG.equals(selected) ? Optional.of(new LocalModel(adapter.get())) : Optional.empty();
    }

    public synchronized Optional<Slot> reserve(UUID attempt) {
        if (queued != null || active != null && (active.uncertain || active.attempt.equals(attempt))) {
            return Optional.empty();
        }
        var ticket = new Slot(Objects.requireNonNull(attempt));
        if (active == null) active = ticket;
        else queued = ticket;
        return Optional.of(ticket);
    }

    public synchronized boolean holds(Slot slot) {
        return slot != null && active == slot && !slot.released && !slot.running && !slot.uncertain;
    }

    public synchronized void release(Slot slot) {
        slot.released = true;
        if (queued == slot) queued = null;
        if (slot.exchange != null && !slot.exchange.isDone()) slot.exchange.cancel(true);
        promote();
    }

    private void promote() {
        if (active == null || !active.released || active.running || active.uncertain) return;
        active = queued;
        queued = null;
    }

    public synchronized CompletableFuture<Reply> generate(Slot slot, Learning.Call intent,
                                                            Ack acknowledgement, long turn, byte[] input) {
        return generate(slot, intent, acknowledgement, turn, input, () -> intent.attempt().repair().isEmpty());
    }

    public synchronized CompletableFuture<Reply> generate(Slot slot, Learning.Call intent,
            Ack acknowledgement, long turn, byte[] input, java.util.function.BooleanSupplier stillPermitted) {
        if (!holds(slot) || !slot.attempt.equals(intent.attempt().run()) || intent.number() != slot.calls + 1 + intent.attempt().initial().calls()
            || !intent.permits(acknowledgement, turn, input)) {
            return CompletableFuture.completedFuture(new Reply(State.UNAVAILABLE, ""));
        }
        byte[] request = input.clone();
        var completion = new CompletableFuture<Reply>();
        slot.calls++;
        slot.running = true;
        Thread.ofVirtual().name("CognitiveCraft model").start(() -> {
            var reply = invoke(slot, request, stillPermitted);
            synchronized (this) {
                slot.exchange = null;
                slot.running = false;
                slot.uncertain = reply.state() == State.STOP_UNCONFIRMED;
                promote();
            }
            completion.complete(reply);
        });
        return completion;
    }

    private Reply invoke(Slot slot, byte[] input, java.util.function.BooleanSupplier stillPermitted) {
        boolean sent = false;
        try {
            var request = object(json(decode(input)));
            if (!TAG.equals(request.get("model")) || !Boolean.FALSE.equals(request.get("stream")) || !verifiedModel(slot)) {
                return new Reply(State.UNAVAILABLE, "");
            }
            if (!stillPermitted.getAsBoolean()) return new Reply(State.UNAVAILABLE, "");
            var pending = startExchange(slot, Resource.CHAT, input);
            sent = true;
            var response = pending.get();
            if (response.status() != 200) return new Reply(State.STOP_UNCONFIRMED, "");
            var result = object(json(decode(response.body())));
            if (!TAG.equals(result.get("model")) || !Boolean.TRUE.equals(result.get("done"))) {
                return new Reply(State.STOP_UNCONFIRMED, "");
            }
            var message = object(result.get("message"));
            Object value = message.get("content");
            if (!"assistant".equals(message.get("role")) || !(value instanceof String answer)
                || answer.getBytes(StandardCharsets.UTF_8).length > 4_096) {
                return new Reply(State.UNAVAILABLE, "");
            }
            return new Reply(State.ANSWERED, answer);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new Reply(sent ? State.STOP_UNCONFIRMED : State.CANCELLED, "");
        } catch (CancellationException cancelled) {
            return new Reply(sent ? State.STOP_UNCONFIRMED : State.CANCELLED, "");
        } catch (IOException | ExecutionException | RuntimeException unavailable) {
            return new Reply(sent ? State.STOP_UNCONFIRMED : State.UNAVAILABLE, "");
        }
    }

    private boolean verifiedModel(Slot slot) throws IOException, InterruptedException, ExecutionException {
        var response = startExchange(slot, Resource.TAGS, new byte[0]).get();
        if (response.status() != 200) return false;
        var result = object(json(decode(response.body())));
        if (!(result.get("models") instanceof List<?> models)) return false;
        Map<?,?> match = null;
        for (Object row : models) {
            var spec = object(row);
            if (!TAG.equals(spec.get("name"))) continue;
            if (match != null) return false;
            match = spec;
        }
        return match != null && DIGEST.equals(match.get("digest"));
    }

    private static String decode(byte[] data) throws IOException {
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString();
    }

    private synchronized CompletableFuture<WireResponse> startExchange(Slot slot, Resource resource, byte[] input) {
        if (active != slot || slot.released) throw new CancellationException();
        slot.exchange = transport.exchange(resource, input);
        return slot.exchange;
    }

    private static Map<?,?> object(Object value) {
        if (value instanceof Map<?,?> object) return object;
        throw new IllegalArgumentException("expected JSON object");
    }

    /** Decode the bounded provider envelope and the exact returned program without repair or coercion. */
    public static Object json(String source) {
        var reader = new Json(source);
        Object value = reader.value(0);
        reader.space();
        if (reader.at != source.length()) throw reader.invalid();
        return value;
    }

    private static final class Json {
        private final String source;
        private int at;
        private Json(String source) { this.source = source; }

        private Object value(int depth) {
            if (depth > 20) throw invalid();
            space();
            if (at == source.length()) throw invalid();
            char head = source.charAt(at);
            if (head == '"') return string();
            if (head == '{') {
                at++;
                var result = new LinkedHashMap<String,Object>();
                if (take('}')) return result;
                do {
                    space();
                    String key = string();
                    if (!take(':') || result.containsKey(key)) throw invalid();
                    result.put(key, value(depth + 1));
                } while (take(','));
                if (!take('}')) throw invalid();
                return result;
            }
            if (head == '[') {
                at++;
                var result = new ArrayList<>();
                if (take(']')) return result;
                do { result.add(value(depth + 1)); } while (take(','));
                if (!take(']')) throw invalid();
                return result;
            }
            if (literal("true")) return true;
            if (literal("false")) return false;
            if (literal("null")) return null;
            int start = at;
            while (at < source.length() && "-+0123456789.eE".indexOf(source.charAt(at)) >= 0) at++;
            var number = source.substring(start, at);
            if (!number.matches("-?(0|[1-9][0-9]*)([.][0-9]+)?([eE][+-]?[0-9]+)?")) throw invalid();
            return number.matches("-?(0|[1-9][0-9]*)")
                ? new java.math.BigInteger(number) : new java.math.BigDecimal(number);
        }

        private String string() {
            if (!take('"')) throw invalid();
            var result = new StringBuilder();
            while (at < source.length()) {
                char value = source.charAt(at++);
                if (value == '"') {
                    if (!StandardCharsets.UTF_8.newEncoder().canEncode(result)) throw invalid();
                    return result.toString();
                }
                if (value < 0x20) throw invalid();
                if (value == '\\') {
                    if (at == source.length()) throw invalid();
                    char escape = source.charAt(at++);
                    value = switch (escape) {
                        case '"', '/', '\\' -> escape;
                        case 'b' -> '\b';
                        case 'f' -> '\f';
                        case 'n' -> '\n';
                        case 'r' -> '\r';
                        case 't' -> '\t';
                        case 'u' -> unicode();
                        default -> throw invalid();
                    };
                }
                result.append(value);
            }
            throw invalid();
        }

        private char unicode() {
            if (at + 4 > source.length()) throw invalid();
            var block = source.substring(at, at + 4);
            if (!block.matches("[0-9a-fA-F]{4}")) throw invalid();
            at += 4;
            return (char) Integer.parseInt(block, 16);
        }

        private boolean take(char expected) {
            space();
            if (at == source.length() || source.charAt(at) != expected) return false;
            at++;
            return true;
        }

        private boolean literal(String expected) {
            if (!source.startsWith(expected, at)) return false;
            at += expected.length();
            return true;
        }

        private void space() {
            while (at < source.length() && " \n\r\t".indexOf(source.charAt(at)) >= 0) at++;
        }

        private IllegalArgumentException invalid() { return new IllegalArgumentException("invalid model JSON"); }
    }
}
