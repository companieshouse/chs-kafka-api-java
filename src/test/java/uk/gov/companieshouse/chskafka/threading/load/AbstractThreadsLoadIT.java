package uk.gov.companieshouse.chskafka.threading.load;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.apache.commons.io.IOUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Virtual threads POC: runs the same three broker scenarios against one thread mode.
 *
 * <p>Excluded from the normal build by the {@code load} tag. Run on demand:
 * <pre>
 * mvn verify -Dskip.unit.tests=true -Dload.tests.excluded= -Dit.test='*ThreadsLoadIT' -Dfailsafe.timeout=600
 * </pre>
 * Tune with {@code -Dload.requests}, {@code -Dload.concurrency}, {@code -Dload.slowBrokerLatencyMs},
 * {@code -Dload.rampUpGapMicros} (gap between request starts, default 2000) and
 * {@code -Dload.requestTimeoutSeconds} (default 60). {@code -Dfailsafe.timeout} kills a stuck run.
 * Progress is printed every 2 s with a {@code [LOAD-PROGRESS]} prefix; results with a
 * {@code [LOAD]} prefix are appended to {@code target/virtual-threads-load-results.csv}.
 *
 * <p>The assertions only check the service behaved sensibly. Performance is compared by
 * reading the results, not asserted.
 */
@Tag("load")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "OTEL_LOG_ENABLED=false",
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.enabled=false",
                // Queue connection bursts instead of resetting them (the OS may cap this lower).
                "server.tomcat.accept-count=1000"
        })
@Import(InFlightRequestsConfig.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
abstract class AbstractThreadsLoadIT {

    private static final String ENDPOINT = "/private/filing-processed";
    private static final String REQUEST_BODY = readResource("/filingprocessed/accepted-request.json");
    private static final int WARM_UP_REQUESTS = 20;

    private static final int REQUESTS = Integer.getInteger("load.requests", 400);
    private static final int CONCURRENCY = Integer.getInteger("load.concurrency", 400);
    private static final long SLOW_BROKER_LATENCY_MS = Long.getLong("load.slowBrokerLatencyMs", 2_000);
    // Well above the producer delivery timeout (10 s) plus Tomcat queuing, but short enough that a
    // lost response fails the run in about a minute instead of hanging it. Override for old timeouts.
    private static final Duration REQUEST_TIMEOUT =
            Duration.ofSeconds(Long.getLong("load.requestTimeoutSeconds", 60));

    @Value("${local.server.port}")
    private int port;

    private final String mode;

    protected AbstractThreadsLoadIT(String mode) {
        this.mode = mode;
    }

    @DynamicPropertySource
    static void kafkaThroughProxy(DynamicPropertyRegistry registry) {
        registry.add("kafka.bootstrap-servers", LoadTestInfrastructure::bootstrapServers);
    }

    @BeforeAll
    void warmUp() throws Exception {
        LoadTestInfrastructure.healthy();
        // Loads topic metadata and warms the JIT so the first scenario isn't penalised.
        LoadRun.execute(mode, "warm-up", uri(), REQUEST_BODY, WARM_UP_REQUESTS, WARM_UP_REQUESTS,
                REQUEST_TIMEOUT);
    }

    @AfterEach
    void restoreBroker() throws IOException {
        LoadTestInfrastructure.healthy();
    }

    @Test
    @Order(1)
    void healthyBroker() throws Exception {
        LoadRun.Result result = run("healthy");

        assertThat(result.count("201")).isEqualTo(REQUESTS);
    }

    @Test
    @Order(2)
    void slowBroker() throws Exception {
        LoadTestInfrastructure.slowBroker(SLOW_BROKER_LATENCY_MS);

        LoadRun.Result result = run("slow-broker");

        // The added latency is well within the producer timeouts, so every publish succeeds.
        assertThat(result.count("201")).isEqualTo(REQUESTS);
    }

    @Test
    @Order(3)
    void brokerDown() throws Exception {
        LoadTestInfrastructure.brokerDown();

        LoadRun.Result result = run("broker-down");

        // Every request must get an answer from the service (a 502 once the producer gives up),
        // rather than the client timing out.
        assertThat(result.count("502")).isEqualTo(REQUESTS);
    }

    private LoadRun.Result run(String scenario) throws Exception {
        return LoadRun.execute(mode, scenario, uri(), REQUEST_BODY, REQUESTS, CONCURRENCY, REQUEST_TIMEOUT);
    }

    private URI uri() {
        return URI.create("http://localhost:" + port + ENDPOINT);
    }

    private static String readResource(String name) {
        try {
            return IOUtils.resourceToString(name, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("Missing test resource " + name, ex);
        }
    }
}

