package uk.gov.companieshouse.chskafka.threading.load;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.HdrHistogram.ConcurrentHistogram;
import org.HdrHistogram.Histogram;

/**
 * Sends a fixed number of HTTP requests at a fixed concurrency and measures the result.
 *
 * <p>The load generator runs in the same JVM as the service, so heap figures include the
 * client side too. Use the numbers to compare thread modes, not as production capacity.
 */
final class LoadRun {

    static final Path RESULTS_FILE = Path.of("target", "virtual-threads-load-results.csv");
    private static final String PINNED_EVENT = "jdk.VirtualThreadPinned";

    /**
     * Gap between starting consecutive requests. Opening hundreds of connections in the same
     * instant overflows the OS accept queue (macOS caps it at kern.ipc.somaxconn = 128), and the
     * kernel resets the excess connections before Tomcat ever sees them. A small gap measures the
     * service instead of the local TCP stack. Set -Dload.rampUpGapMicros=0 to send in one burst.
     */
    private static final long RAMP_UP_GAP_MICROS = Long.getLong("load.rampUpGapMicros", 2_000);
    private static final int CONNECT_ATTEMPTS = 2;
    private static final int FAILED_IDS_SHOWN = 20;
    private static final Duration PROGRESS_INTERVAL = Duration.ofSeconds(2);

    private LoadRun() {
    }

    record Result(String mode, String scenario, int requests, int concurrency, long durationMs,
                  Map<String, Long> outcomes, Histogram latencyMs, int peakInFlight,
                  long peakHeapMb, long pinnedEvents, List<Integer> failedRequests) {

        double requestsPerSecond() {
            return durationMs == 0 ? 0 : requests * 1000.0 / durationMs;
        }

        long count(String outcome) {
            return outcomes.getOrDefault(outcome, 0L);
        }

        String summary() {
            return ("%-8s %-12s requests=%d concurrency=%d duration=%dms rps=%.1f p50=%dms p99=%dms max=%dms "
                    + "peakInFlight=%d peakHeap=%dMB pinnedEvents=%d outcomes=%s").formatted(
                    mode, scenario, requests, concurrency, durationMs, requestsPerSecond(),
                    latencyMs.getValueAtPercentile(50), latencyMs.getValueAtPercentile(99),
                    latencyMs.getMaxValue(), peakInFlight, peakHeapMb, pinnedEvents, outcomes)
                    + (failedRequests.isEmpty() ? "" : " failedRequestIds(first %d)=%s".formatted(
                    FAILED_IDS_SHOWN, failedRequests.stream().sorted().limit(FAILED_IDS_SHOWN)
                            .map(id -> "load-test-" + id).toList()));
        }

        String csvRow() {
            return String.join(",", mode, scenario, String.valueOf(requests), String.valueOf(concurrency),
                    String.valueOf(durationMs), "%.1f".formatted(requestsPerSecond()),
                    String.valueOf(latencyMs.getValueAtPercentile(50)),
                    String.valueOf(latencyMs.getValueAtPercentile(99)),
                    String.valueOf(latencyMs.getMaxValue()), String.valueOf(peakInFlight),
                    String.valueOf(peakHeapMb), String.valueOf(pinnedEvents),
                    "\"" + outcomes + "\"");
        }
    }

    static Result execute(String mode, String scenario, URI uri, String body,
                          int requests, int concurrency, Duration requestTimeout) throws Exception {
        ConcurrentHistogram latency = new ConcurrentHistogram(3);
        Map<String, LongAdder> outcomes = new ConcurrentHashMap<>();
        Semaphore permits = new Semaphore(concurrency);
        AtomicLong peakHeap = new AtomicLong();
        Queue<Integer> failedRequests = new ConcurrentLinkedQueue<>();

        InFlightRequestsConfig.resetPeak();
        try (Recording recording = startPinningRecording();
             HttpClient client = HttpClient.newBuilder()
                     .version(HttpClient.Version.HTTP_1_1)
                     .connectTimeout(Duration.ofSeconds(10))
                     .build();
             ExecutorService senders = Executors.newVirtualThreadPerTaskExecutor()) {

            Thread sampler = Thread.ofVirtual().start(() -> sampleHeap(peakHeap));
            long start = System.nanoTime();
            LongAdder sent = new LongAdder();
            LongAdder completed = new LongAdder();
            Thread progress = Thread.ofVirtual().start(
                    () -> reportProgress(mode, scenario, requests, start, sent, completed));
            for (int i = 0; i < requests; i++) {
                permits.acquire();
                if (i > 0 && RAMP_UP_GAP_MICROS > 0) {
                    LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(RAMP_UP_GAP_MICROS));
                }
                int requestNumber = i;
                sent.increment();
                senders.submit(() -> {
                    try {
                        String outcome = send(client, uri, body, requestNumber, requestTimeout, latency);
                        if (!Character.isDigit(outcome.charAt(0))) {
                            failedRequests.add(requestNumber);
                        }
                        outcomes.computeIfAbsent(outcome, key -> new LongAdder()).increment();
                    } finally {
                        completed.increment();
                        permits.release();
                    }
                });
            }
            senders.shutdown();
            senders.close(); // waits for every request to finish
            long durationMs = Duration.ofNanos(System.nanoTime() - start).toMillis();
            progress.interrupt();
            sampler.interrupt();

            recording.stop();
            Map<String, Long> outcomeCounts = new TreeMap<>();
            outcomes.forEach((key, value) -> outcomeCounts.put(key, value.sum()));

            Result result = new Result(mode, scenario, requests, concurrency, durationMs, outcomeCounts,
                    latency, InFlightRequestsConfig.peak(), peakHeap.get() / (1024 * 1024),
                    countPinnedEvents(recording), List.copyOf(failedRequests));
            report(result);
            return result;
        }
    }

    private static String send(HttpClient client, URI uri, String body, int requestNumber,
                               Duration timeout, ConcurrentHistogram latency) {
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("ERIC-Identity", "123")
                .header("ERIC-Identity-Type", "key")
                .header("ERIC-Authorised-Key-Privileges", "internal-app")
                .header("X-Request-Id", "load-test-" + requestNumber)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        long start = System.nanoTime();
        String outcome = null;
        for (int attempt = 1; outcome == null; attempt++) {
            try {
                outcome = String.valueOf(client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
            } catch (ConnectException ex) {
                // The connection was never established, so the request never reached the service
                // and retrying cannot publish a duplicate. Any other IOException is not retried.
                if (attempt >= CONNECT_ATTEMPTS) {
                    outcome = describe(ex);
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                outcome = "interrupted";
            } catch (IOException ex) {
                outcome = describe(ex);
            }
        }
        latency.recordValue(Math.max(0, Duration.ofNanos(System.nanoTime() - start).toMillis()));
        return outcome;
    }

    // Keep the message: "IOException" alone does not say whether the connection was refused or reset.
    private static String describe(IOException ex) {
        return ex.getClass().getSimpleName() + ": " + ex.getMessage();
    }

    private static Recording startPinningRecording() {
        Recording recording = new Recording();
        recording.enable(PINNED_EVENT).withThreshold(Duration.ofMillis(20)).withStackTrace();
        recording.start();
        return recording;
    }

    private static long countPinnedEvents(Recording recording) throws IOException {
        Path dump = Files.createTempFile("virtual-threads-pinning", ".jfr");
        try {
            recording.dump(dump);
            long count = 0;
            for (RecordedEvent event : RecordingFile.readAllEvents(dump)) {
                if (PINNED_EVENT.equals(event.getEventType().getName())) {
                    count++;
                    if (count == 1 && event.getStackTrace() != null) {
                        System.out.println("First pinned stack: " + event.getStackTrace().getFrames().stream()
                                .limit(8).map(frame -> frame.getMethod().getType().getName() + "."
                                        + frame.getMethod().getName()).toList());
                    }
                }
            }
            return count;
        } finally {
            Files.deleteIfExists(dump);
        }
    }

    /**
     * Prints a line every few seconds so long scenarios (a slow or unavailable broker) are visibly
     * progressing rather than looking hung.
     */
    private static void reportProgress(String mode, String scenario, int requests, long start,
                                       LongAdder sent, LongAdder completed) {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Thread.sleep(PROGRESS_INTERVAL.toMillis());
            } catch (InterruptedException ex) {
                return;
            }
            long done = completed.sum();
            System.out.printf("[LOAD-PROGRESS] %-8s %-12s elapsed=%ds sent=%d/%d completed=%d inFlight=%d%n",
                    mode, scenario, Duration.ofNanos(System.nanoTime() - start).toSeconds(),
                    sent.sum(), requests, done, sent.sum() - done);
        }
    }

    private static void sampleHeap(AtomicLong peakHeap) {
        MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
        while (!Thread.currentThread().isInterrupted()) {
            peakHeap.accumulateAndGet(memory.getHeapMemoryUsage().getUsed(), Math::max);
            try {
                Thread.sleep(50);
            } catch (InterruptedException ex) {
                return;
            }
        }
    }

    private static void report(Result result) {
        System.out.println("[LOAD] " + result.summary());
        try {
            Files.createDirectories(RESULTS_FILE.getParent());
            if (Files.notExists(RESULTS_FILE)) {
                Files.writeString(RESULTS_FILE, "mode,scenario,requests,concurrency,durationMs,rps,"
                        + "p50Ms,p99Ms,maxMs,peakInFlight,peakHeapMb,pinnedEvents,outcomes\n");
            }
            Files.writeString(RESULTS_FILE, result.csvRow() + "\n", StandardOpenOption.APPEND);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }
}
