package com.mymarz.source;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Reads HTTP responses with a limit on their size and on the time until the last byte. The timeout of an
 * {@link HttpRequest} is not enough for that, because it can end when the headers arrive.
 *
 * <p>Used by one thread at a time, except for {@link #stop}.</p>
 */
final class BoundedHttpReader {

    /** The body is larger than permitted. The message does not contain any part of it. */
    static final class ResponseTooLargeException extends IOException {
        ResponseTooLargeException(int maxBytes) {
            super("the response is larger than " + maxBytes + " bytes (marz.http.max-response-bytes)");
        }
    }

    private final int maxBytes;
    private final Duration timeout;
    private final HttpClient client;
    private volatile Transfer current;
    private volatile boolean stopped;

    BoundedHttpReader(int maxBytes, Duration timeout) {
        this.maxBytes = maxBytes;
        this.timeout = timeout;
        // A redirect could lead from HTTPS to HTTP, or to a host that nobody configured.
        this.client = HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    /**
     * Send a request and wait for the whole response. The connection is closed when this fails.
     *
     * @return the response; its body is empty unless the status is 200
     * @throws ResponseTooLargeException if the body of a response with status 200 exceeds the limit
     * @throws IOException               if the response is not complete in time, or cannot be read
     * @throws CancellationException     if {@link #stop} was called
     */
    HttpResponse<String> send(HttpRequest.Builder request) throws IOException, InterruptedException {
        Transfer transfer = new Transfer(maxBytes);
        transfer.exchange = client.sendAsync(request.timeout(timeout).build(), transfer);
        current = transfer;
        try {
            if (stopped) throw new CancellationException();
            return transfer.exchange.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            throw new HttpTimeoutException("the response was not complete in time");
        } catch (ExecutionException e) {
            if (stopped) throw new CancellationException(); // the client can report it as an IOException
            throw e.getCause() instanceof IOException io ? io : new IOException(e.getCause());
        } finally {
            current = null;
            transfer.cancel(); // has no effect on a complete response
        }
    }

    /** Abort the current request, if any, and refuse others until {@link #resume}. */
    void stop() {
        stopped = true;
        Transfer transfer = current;
        if (transfer != null) transfer.cancel();
    }

    void resume() {
        stopped = false;
    }

    /** One request. Chooses how the body is read once the status is known. */
    private static final class Transfer implements HttpResponse.BodyHandler<String> {
        private final int maxBytes;
        private CompletableFuture<HttpResponse<String>> exchange;
        private volatile BoundedBody body;

        Transfer(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override
        public HttpResponse.BodySubscriber<String> apply(HttpResponse.ResponseInfo info) {
            boolean used = info.statusCode() == 200;
            // The standard subscriber decodes the text, with the charset of the Content-Type header.
            var text = used ? HttpResponse.BodyHandlers.ofString().apply(info) : HttpResponse.BodySubscribers.replacing("");
            long announced = info.headers().firstValueAsLong("Content-Length").orElse(-1);
            body = new BoundedBody(text, used, announced, maxBytes);
            return body;
        }

        void cancel() {
            if (exchange.isDone() && !exchange.isCompletedExceptionally()) return;
            exchange.cancel(true);
            BoundedBody started = body;
            if (started != null) started.cancel();
        }
    }

    /** Passes a body on until it exceeds the limit. Bytes are counted before they are stored or decoded. */
    private static final class BoundedBody implements HttpResponse.BodySubscriber<String> {
        private final HttpResponse.BodySubscriber<String> text;
        /** Whether the body matters. If not, exceeding the limit only ends the transfer. */
        private final boolean used;
        private final long announced;
        private final int maxBytes;
        private final CompletableFuture<String> result = new CompletableFuture<>();
        private volatile Flow.Subscription subscription;
        private long received;

        BoundedBody(HttpResponse.BodySubscriber<String> text, boolean used, long announced, int maxBytes) {
            this.text = text;
            this.used = used;
            this.announced = announced;
            this.maxBytes = maxBytes;
            text.getBody().whenComplete((body, failure) -> {
                if (failure == null) result.complete(body);
                else result.completeExceptionally(failure);
            });
        }

        @Override
        public CompletionStage<String> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            if (announced > maxBytes) reject();
            else text.onSubscribe(subscription);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            if (result.isDone()) return;
            for (ByteBuffer buffer : buffers) received += buffer.remaining();
            if (received > maxBytes) reject();
            else text.onNext(buffers);
        }

        private void reject() {
            if (used) result.completeExceptionally(new ResponseTooLargeException(maxBytes));
            else result.complete("");
            cancel();
        }

        void cancel() {
            Flow.Subscription started = subscription;
            if (started != null) started.cancel();
        }

        @Override
        public void onError(Throwable failure) {
            text.onError(failure);
        }

        @Override
        public void onComplete() {
            if (!result.isDone()) text.onComplete();
        }
    }
}
