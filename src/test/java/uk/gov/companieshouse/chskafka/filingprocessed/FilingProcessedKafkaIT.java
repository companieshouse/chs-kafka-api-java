package uk.gov.companieshouse.chskafka.filingprocessed;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.apache.avro.io.DatumReader;
import org.apache.avro.io.Decoder;
import org.apache.avro.io.DecoderFactory;
import org.apache.avro.specific.SpecificDatumReader;
import org.apache.commons.io.IOUtils;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.errors.TimeoutException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.kafka.ConfluentKafkaContainer;
import uk.gov.companieshouse.chskafka.common.TestKafkaConfig;
import uk.gov.companieshouse.chskafka.common.exception.BadGatewayException;
import uk.gov.companieshouse.filing.processed.FilingProcessed;

@AutoConfigureMockMvc
@Import(TestKafkaConfig.class)
@SpringBootTest(properties = {
        "kafka.topic.filing-processed=filing-processed",
        "kafka.producer.max-block-ms=5000",
        "kafka.producer.request-timeout-ms=500",
        "kafka.producer.delivery-timeout-ms=6000"
})
class FilingProcessedKafkaIT {

    private static final String TOPIC = "filing-processed";
    private static final Duration DELIVERY_TIMEOUT = Duration.ofSeconds(6);
    private static final ConfluentKafkaContainer kafka = new ConfluentKafkaContainer("confluentinc/cp-kafka:7.6.1");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private KafkaConsumer<String, byte[]> testConsumer;

    @BeforeAll
    static void startKafka() {
        kafka.start();
    }

    @AfterAll
    static void stopKafka() {
        kafka.stop();
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("kafka.bootstrap-servers", kafka::getBootstrapServers);
    }

    @BeforeEach
    void warmUpProducer() throws Exception {
        testConsumer.subscribe(List.of(TOPIC));
        publishRequest(uniqueTransactionId()).andExpect(status().isCreated());
        KafkaTestUtils.getSingleRecord(testConsumer, TOPIC, Duration.ofSeconds(10));
    }

    @Test
    void shouldRetryAndPublishWhenKafkaResumesBeforeDeliveryTimeout() throws Exception {
        String transactionId = uniqueTransactionId();

        pauseKafka();
        try (var executor = Executors.newSingleThreadExecutor()) {
            try {
                var response = executor.submit(() -> publishRequest(transactionId));
                await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(4)).until(() -> !response.isDone());
                assertFalse(response.isDone(), "The request should wait while Kafka is paused");

                unpauseKafka();
                response.get(15, TimeUnit.SECONDS).andExpect(status().isCreated());
            } finally {
                unpauseKafkaIfPaused();
            }
        }

        ConsumerRecord<String, byte[]> consumerRecord =
                KafkaTestUtils.getSingleRecord(testConsumer, TOPIC, Duration.ofSeconds(10));
        assertEquals(transactionId, deserialise(consumerRecord.value()).getSubmission().getTransactionId(),
                "The published record should match the request transaction id");
        assertEquals(0, testConsumer.poll(Duration.ofMillis(500)).count());
    }

    @Test
    void shouldReturn502WhenKafkaPublishTimesOut() throws Exception {
        ResultActions response;
        long elapsedNanos;
        String transactionId = uniqueTransactionId();

        pauseKafka();
        try (var executor = Executors.newSingleThreadExecutor()) {
            try {
                long startedAt = System.nanoTime();
                response = executor.submit(() -> publishRequest(transactionId)).get(20, TimeUnit.SECONDS);
                elapsedNanos = System.nanoTime() - startedAt;
            } finally {
                unpauseKafkaIfPaused();
            }
        }

        response.andExpectAll(status().isBadGateway(),
                jsonPath("$.title").value(HttpStatus.BAD_GATEWAY.getReasonPhrase()),
                jsonPath("$.status").value(HttpStatus.BAD_GATEWAY.value()),
                jsonPath("$.detail").value("Bad gateway"),
                jsonPath("$.instance").value("/private/filing-processed"));
        assertTrue(Duration.ofNanos(elapsedNanos).compareTo(DELIVERY_TIMEOUT) >= 0,
                "The request should wait for the configured delivery timeout");
        Exception exception = response.andReturn().getResolvedException();
        assertNotNull(exception);
        assertInstanceOf(BadGatewayException.class, exception);
        assertInstanceOf(TimeoutException.class, NestedExceptionUtils.getMostSpecificCause(exception));
    }

    private ResultActions publishRequest(String transactionId) throws Exception {
        String requestBody = IOUtils.resourceToString(
                "/filingprocessed/accepted-request.json", StandardCharsets.UTF_8)
                .replace("\"transaction_id\": \"021787-298317-763347\"",
                        "\"transaction_id\": \"" + transactionId + "\"");

        return mockMvc.perform(post("/private/filing-processed")
                .header("ERIC-Identity", "123")
                .header("ERIC-Identity-Type", "key")
                .header("ERIC-Authorised-Key-Privileges", "internal-app")
                .header("X-Request-Id", transactionId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(requestBody));
    }

    private static String uniqueTransactionId() {
        return "it-" + UUID.randomUUID();
    }

    private static FilingProcessed deserialise(byte[] payload) throws Exception {
        Decoder decoder = DecoderFactory.get().binaryDecoder(payload, null);
        DatumReader<FilingProcessed> reader = new SpecificDatumReader<>(FilingProcessed.class);
        return reader.read(null, decoder);
    }

    private static void pauseKafka() {
        try (var command = kafka.getDockerClient().pauseContainerCmd(kafka.getContainerId())) {
            command.exec();
        }
    }

    private static void unpauseKafka() {
        try (var command = kafka.getDockerClient().unpauseContainerCmd(kafka.getContainerId())) {
            command.exec();
        }
    }

    private static void unpauseKafkaIfPaused() {
        try (var command = kafka.getDockerClient().inspectContainerCmd(kafka.getContainerId())) {
            if (Boolean.TRUE.equals(command.exec().getState().getPaused())) {
                unpauseKafka();
            }
        }
    }
}