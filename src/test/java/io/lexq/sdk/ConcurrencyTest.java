package io.lexq.sdk;

import static io.lexq.sdk.FakeLexq.FALLBACK;
import static io.lexq.sdk.FakeLexq.decision;
import static io.lexq.sdk.FakeLexq.decisionOf;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** One client is safe to use from many concurrent calls, as safeguard 3 in spec/SPEC.md says. */
class ConcurrencyTest {

    @Test
    void oneClientServesManyThreadsAndManyAsynchronousCallsAtOnce() throws Exception {
        int threads = 16;
        int callsPerThread = 25;
        int asynchronous = 200;
        try (FakeLexq lexq = FakeLexq.start(decision())) {
            LexqClient client = lexq.client().build();
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            try {
                List<Future<?>> blocking = new ArrayList<>();
                for (int thread = 0; thread < threads; thread++) {
                    blocking.add(pool.submit(() -> {
                        for (int call = 0; call < callsPerThread; call++) {
                            decisionOf(client.execute("group-1", Map.of("call", call), FALLBACK));
                        }
                        return null;
                    }));
                }
                List<CompletableFuture<ExecuteResult<String>>> futures = new ArrayList<>();
                for (int call = 0; call < asynchronous; call++) {
                    futures.add(client.executeAsync("group-1", Map.of("call", call), FALLBACK));
                }
                for (Future<?> future : blocking) {
                    future.get(30, TimeUnit.SECONDS);
                }
                for (CompletableFuture<ExecuteResult<String>> future : futures) {
                    decisionOf(future.get(30, TimeUnit.SECONDS));
                }
            } finally {
                pool.shutdownNow();
            }
            assertEquals(threads * callsPerThread + asynchronous, lexq.received.size());
        }
    }
}
