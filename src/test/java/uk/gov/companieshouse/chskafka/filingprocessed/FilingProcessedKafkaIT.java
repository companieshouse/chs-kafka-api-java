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
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.apache.commons.io.IOUtils;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.errors.TimeoutException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.kafka.ConfluentKafkaContainer;
import uk.gov.companieshouse.chskafka.common.TestKafkaConfig;
import uk.gov.companieshouse.chskafka.common.exception.BadGatewayException;
import uk.gov.companieshouse.chskafka.common.kafka.KafkaProducer;
import uk.gov.companieshouse.filing.processed.FilingProcessed;

@AutoConfigureMockMvc
@Import(TestKafkaConfig.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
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

    @Autowired
    @Qualifier("filingProcessedProducer")
    private KafkaProducer<FilingProcessed> kafkaProducer;

    @Autowired
    private ApplicationContext applicationContext;

    @Value("${kafka.producer.max-block-ms}")
    private int maxBlockMs;

    @Value("${kafka.producer.request-timeout-ms}")
    private int requestTimeoutMs;

    @Value("${kafka.producer.delivery-timeout-ms}")
    private int deliveryTimeoutMs;

    @BeforeAll
    static void startKafka() {
        kafka.start();
    }

    @AfterAll
    static void stopKafka(@Autowired @Qualifier("filingProcessedProducer") KafkaProducer<FilingProcessed> producer) {
        try {
            kafkaTemplate(producer).getProducerFactory().reset();
        } finally {
            kafka.stop();
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("kafka.bootstrap-servers", kafka::getBootstrapServers);
    }

    @BeforeEach
    void warmUpProducer() throws Exception {
        testConsumer.subscribe(List.of(TOPIC));
        publishRequest().andExpect(status().isCreated());
        KafkaTestUtils.getSingleRecord(testConsumer, TOPIC, Duration.ofSeconds(10));
    }

    @Test
    void shouldConfigureKafkaProducerTimeoutsAndIdempotence() {
        Map<String, ?> producers = applicationContext.getBeansOfType(KafkaProducer.class);
        assertFalse(producers.isEmpty());

        for (Map.Entry<String, ?> producerBean : producers.entrySet()) {
            KafkaProducer<?> producer = assertInstanceOf(KafkaProducer.class, producerBean.getValue());
            Map<String, Object> config = kafkaTemplate(producer).getProducerFactory().getConfigurationProperties();
            String beanName = producerBean.getKey();

            assertEquals(kafka.getBootstrapServers(), config.get(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG), beanName);
            assertEquals("all", config.get(ProducerConfig.ACKS_CONFIG), beanName);
            assertEquals(true, config.get(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG), beanName);
            assertEquals(maxBlockMs, config.get(ProducerConfig.MAX_BLOCK_MS_CONFIG), beanName);
            assertEquals(requestTimeoutMs, config.get(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG), beanName);
            assertEquals(deliveryTimeoutMs, config.get(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG), beanName);
            assertTrue((int) config.get(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG)
                    >= (int) config.get(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG), beanName);
        }
    }

    @Test
    void shouldRetryAndPublishWhenKafkaResumesBeforeDeliveryTimeout() throws Exception {
        double initialRetries = retryCount();

        kafka.getDockerClient().pauseContainerCmd(kafka.getContainerId()).exec();
        try (var executor = Executors.newSingleThreadExecutor()) {
            try {
                var response = executor.submit(this::publishRequest);
                await().atMost(Duration.ofSeconds(4)).until(() -> retryCount() > initialRetries);
                assertFalse(response.isDone(), "The request should wait while Kafka is paused");

                kafka.getDockerClient().unpauseContainerCmd(kafka.getContainerId()).exec();
                response.get(15, TimeUnit.SECONDS).andExpect(status().isCreated());
            } finally {
                unpauseKafkaIfPaused();
            }
        }

        KafkaTestUtils.getSingleRecord(testConsumer, TOPIC, Duration.ofSeconds(10));
        assertEquals(0, testConsumer.poll(Duration.ofMillis(500)).count());
    }

    @Test
    void shouldReturn502WhenKafkaPublishTimesOut() throws Exception {
        double initialRetries = retryCount();
        ResultActions response;
        long elapsedNanos;

        kafka.getDockerClient().pauseContainerCmd(kafka.getContainerId()).exec();
        try (var executor = Executors.newSingleThreadExecutor()) {
            try {
                long startedAt = System.nanoTime();
                response = executor.submit(this::publishRequest).get(20, TimeUnit.SECONDS);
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
        assertTrue(retryCount() > initialRetries, "The producer should retry before the delivery timeout");
        assertTrue(Duration.ofNanos(elapsedNanos).compareTo(DELIVERY_TIMEOUT) >= 0,
                "The request should wait for the configured delivery timeout");
        Exception exception = response.andReturn().getResolvedException();
        assertNotNull(exception);
        assertInstanceOf(BadGatewayException.class, exception);
        assertInstanceOf(TimeoutException.class, NestedExceptionUtils.getMostSpecificCause(exception));
    }

    private ResultActions publishRequest() throws Exception {
        String requestBody = IOUtils.resourceToString(
                "/filingprocessed/accepted-request.json", StandardCharsets.UTF_8);

        return mockMvc.perform(post("/private/filing-processed")
                .header("ERIC-Identity", "123")
                .header("ERIC-Identity-Type", "key")
                .header("ERIC-Authorised-Key-Privileges", "internal-app")
                .header("X-Request-Id", "test-request-id")
                .contentType(MediaType.APPLICATION_JSON)
                .content(requestBody));
    }

    private double retryCount() {
        return kafkaTemplate(kafkaProducer).metrics().entrySet().stream()
                .filter(entry -> entry.getKey().group().equals("producer-metrics")
                        && entry.getKey().name().equals("record-retry-total"))
                .mapToDouble(entry -> assertInstanceOf(Number.class, entry.getValue().metricValue()).doubleValue())
                .sum();
    }

    private static KafkaTemplate<?, ?> kafkaTemplate(KafkaProducer<?> producer) {
        return assertInstanceOf(KafkaTemplate.class, ReflectionTestUtils.getField(producer, "kafkaTemplate"));
    }

    private void unpauseKafkaIfPaused() {
        if (Boolean.TRUE.equals(kafka.getDockerClient().inspectContainerCmd(kafka.getContainerId()).exec()
                .getState().getPaused())) {
            kafka.getDockerClient().unpauseContainerCmd(kafka.getContainerId()).exec();
        }
    }
}
