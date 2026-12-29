package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.concurrent.*;
import static cn.agentlens.AgentClient.CallFailure;
import static cn.agentlens.Json.*;

/** All target adapters use direct, bounded, non-redirecting HTTP. */
final class AgentTransport {
    private final HttpClient http = HttpClient.newBuilder()
        .proxy(HttpClient.Builder.NO_PROXY).followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(java.time.Duration.ofSeconds(5)).build();

    record Reply(int status, byte[] bytes) {
        JsonNode json() throws CallFailure {
            try {
                JsonNode value = M.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(bytes);
                if (value != null && value.isObject()) return value;
            } catch (IOException ignored) { /* Never propagate an upstream body. */ }
            throw new CallFailure("INVALID_RESPONSE", false);
        }
        JsonNode checked(String secret) throws CallFailure {
            var value = json();
            if (secret != null && containsSecret(value,secret)) throw new CallFailure("INVALID_RESPONSE",false);
            return value;
        }
        private boolean containsSecret(JsonNode node, String secret) {
            if (node.isTextual()) return node.textValue().contains(secret);
            if (node.isObject()) {
                for (var e:node.properties())
                    if (e.getKey().contains(secret) || containsSecret(e.getValue(),secret)) return true;
            } else if (node.isArray()) {
                for (var child:node) if (containsSecret(child,secret)) return true;
            }
            return false;
        }
        boolean ok() { return status >= 200 && status < 300; }
    }

    Reply send(HttpRequest request) throws CallFailure, InterruptedException {
        return send(request,null);
    }

    Reply send(HttpRequest request, BooleanSupplier cancelled) throws CallFailure, InterruptedException {
        long end = System.nanoTime()+request.timeout().orElseThrow().toNanos();
        var future = http.sendAsync(request, info -> new BoundedBody());
        try {
            // Include slow response bodies in the deadline, also on JDK 21.
            while (true) {
                if (cancelled != null && cancelled.getAsBoolean()) throw new CallFailure("USER_CANCELLED",false);
                long left = end - System.nanoTime();
                if (left<=0) throw new CallFailure("TIMEOUT",true);
                try {
                    var response = future.get(cancelled == null ? left : Math.min(left,250_000_000L),TimeUnit.NANOSECONDS);
                    return new Reply(response.statusCode(),response.body());
                } catch (TimeoutException ignored) { /* Recheck cancellation and absolute deadline. */ }
            }
        } catch (ExecutionException e) {
            for (Throwable cause = e.getCause(); cause != null; cause = cause.getCause()) {
                if (cause instanceof Oversize) throw new CallFailure("RESPONSE_TOO_LARGE", false);
                if (cause instanceof HttpTimeoutException) throw new CallFailure("TIMEOUT", true);
                if (cause instanceof java.net.ConnectException) throw new CallFailure("OFFLINE", true);
            }
            throw new CallFailure("CONNECTION_OR_PROTOCOL_ERROR", true);
        } finally {
            if (!future.isDone()) future.cancel(true);
        }
    }

    private static final class Oversize extends IOException {}
    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> body = HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private int remaining = 1_048_576;
        public CompletionStage<byte[]> getBody() { return body.getBody(); }
        public void onSubscribe(Flow.Subscription s) { subscription = s; body.onSubscribe(s); }
        public void onNext(List<ByteBuffer> buffers) {
            for (var buffer : buffers) {
                remaining -= buffer.remaining();
                if (remaining < 0) {
                    subscription.cancel();
                    body.onError(new Oversize());
                    return;
                }
            }
            body.onNext(buffers);
        }
        public void onError(Throwable failure) { body.onError(failure); }
        public void onComplete() { body.onComplete(); }
    }
}
