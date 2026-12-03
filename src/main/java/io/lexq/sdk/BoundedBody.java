package io.lexq.sdk;

import java.net.http.HttpResponse.BodyHandler;
import java.net.http.HttpResponse.BodySubscriber;
import java.net.http.HttpResponse.ResponseInfo;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/**
 * Reads a response body of at most {@link Contract#MAX_RESPONSE_BYTES} bytes, for every status. The
 * body is {@code null} when the response is larger. A body whose {@code Content-Length} is larger is
 * not read at all. The limit bounds the bytes read, not the memory the values take once
 * {@link JsonReader} builds them.
 */
final class BoundedBody implements BodyHandler<byte[]> {
    static final BoundedBody HANDLER = new BoundedBody(Contract.MAX_RESPONSE_BYTES);

    private final long maxBytes;

    private BoundedBody(long maxBytes) {
        this.maxBytes = maxBytes;
    }

    @Override
    public BodySubscriber<byte[]> apply(ResponseInfo info) {
        long declared;
        try {
            declared = info.headers().firstValueAsLong("content-length").orElse(-1);
        } catch (NumberFormatException e) {
            declared = -1;
        }
        return new Reader(maxBytes, declared > maxBytes);
    }

    private static final class Reader implements BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        // The HTTP client no longer uses a buffer once it passes it on, so the reader keeps them.
        private final List<ByteBuffer> buffers = new ArrayList<>();
        private final long maxBytes;
        private final boolean declaredTooLarge;
        private Flow.Subscription subscription;
        private long size;

        Reader(long maxBytes, boolean declaredTooLarge) {
            this.maxBytes = maxBytes;
            this.declaredTooLarge = declaredTooLarge;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            if (declaredTooLarge) {
                subscription.cancel();
                body.complete(null);
            } else {
                subscription.request(Long.MAX_VALUE);
            }
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (body.isDone()) {
                return;
            }
            for (ByteBuffer item : items) {
                size += item.remaining();
            }
            if (size > maxBytes) {
                buffers.clear();
                subscription.cancel();
                body.complete(null);
                return;
            }
            buffers.addAll(items);
        }

        @Override
        public void onError(Throwable failure) {
            buffers.clear();
            body.completeExceptionally(failure);
        }

        @Override
        public void onComplete() {
            if (body.isDone()) {
                return;
            }
            byte[] bytes = new byte[(int) size];
            int at = 0;
            for (ByteBuffer buffer : buffers) {
                int length = buffer.remaining();
                buffer.get(bytes, at, length);
                at += length;
            }
            buffers.clear();
            body.complete(bytes);
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return body;
        }
    }
}
