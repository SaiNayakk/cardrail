package app.cardrail.common.trace;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

class TraceReporterTest {

    private final ObjectMapper json = new ObjectMapper();
    private final Set<String> received = ConcurrentHashMap.newKeySet();
    private final CountDownLatch open = new CountDownLatch(1);
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private HttpServer server;
    private TraceReporter reporter;

    /** A trace service that answers nothing until {@code open} is released. */
    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 200);
        server.setExecutor(threads);
        server.createContext("/internal/v1/events", exchange -> {
            String key = json.readTree(exchange.getRequestBody()).get("traceKey").asText();
            try {
                open.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            received.add(key);
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
        });
        server.start();
        reporter = new TraceReporter("railnet", "http://127.0.0.1:" + server.getAddress().getPort(), "key", json);
    }

    @AfterEach
    void stop() {
        open.countDown();
        server.stop(0);
        threads.shutdownNow();
    }

    @Test
    void aBurstLargerThanTheInFlightLimitAllArrives() throws Exception {
        for (int i = 0; i < 500; i++) {
            note(i);
        }
        open.countDown();
        waitUntilReceived(500);
        assertThat(received).hasSize(500);
        assertThat(reporter.dropped()).isZero();
    }

    @Test
    void aFullBacklogDropsReportsWithoutHoldingUpTheCaller() {
        Instant start = Instant.now();
        for (int i = 0; i < 1_500; i++) {
            note(i);
        }
        // 64 in flight and 1,000 waiting; the server answers nothing, and a report only times out after 2 seconds
        assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofSeconds(2));
        assertThat(reporter.dropped()).isEqualTo(1_500 - 1_064);
    }

    private void note(int i) {
        reporter.note("rrn-" + i, "railnet", "kestrel", "Cleared: sale", Map.of("n", i));
    }

    private void waitUntilReceived(int count) throws InterruptedException {
        Instant deadline = Instant.now().plusSeconds(15);
        while (received.size() < count && Instant.now().isBefore(deadline)) {
            Thread.sleep(20);
        }
    }
}
