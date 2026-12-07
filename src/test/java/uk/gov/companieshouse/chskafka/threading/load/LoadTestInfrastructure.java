package uk.gov.companieshouse.chskafka.threading.load;

import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import eu.rekawek.toxiproxy.model.ToxicDirection;
import java.io.IOException;
import java.io.UncheckedIOException;
import org.apache.avro.util.ClassSecurityValidator;
import org.testcontainers.containers.Network;
import org.testcontainers.kafka.ConfluentKafkaContainer;
import org.testcontainers.toxiproxy.ToxiproxyContainer;

/**
 * Kafka behind a Toxiproxy, shared by every load test class in the JVM.
 *
 * <p>The service connects to Kafka only through the proxy. Kafka advertises the proxy's
 * address on a dedicated listener, so the metadata the client receives also points back
 * at the proxy. That lets the tests add latency or cut the connection to the broker.
 */
final class LoadTestInfrastructure {

    private static final String TOXIPROXY_IMAGE = "ghcr.io/shopify/toxiproxy:2.12.0";
    private static final String KAFKA_IMAGE = "confluentinc/cp-kafka:7.6.1";
    private static final String KAFKA_ALIAS = "kafka";
    private static final String PROXIED_LISTENER = KAFKA_ALIAS + ":19092";
    private static final int PROXY_PORT = 8666;
    private static final String LATENCY_TOXIC = "broker-latency";

    private static final Network NETWORK = Network.newNetwork();
    private static final ToxiproxyContainer TOXIPROXY = new ToxiproxyContainer(TOXIPROXY_IMAGE)
            .withNetwork(NETWORK);
    private static final ConfluentKafkaContainer KAFKA = new ConfluentKafkaContainer(KAFKA_IMAGE)
            .withNetwork(NETWORK)
            .withNetworkAliases(KAFKA_ALIAS)
            .withListener(PROXIED_LISTENER,
                    () -> TOXIPROXY.getHost() + ":" + TOXIPROXY.getMappedPort(PROXY_PORT));

    private static Proxy proxy;

    private LoadTestInfrastructure() {
    }

    static synchronized void start() {
        if (proxy != null) {
            return;
        }
        // Matches AbstractControllerIT: Avro 1.12+ requires explicit class trust.
        ClassSecurityValidator.setGlobal(clazz -> true);
        // Toxiproxy must start first: Kafka reads the proxy's mapped port when it starts.
        TOXIPROXY.start();
        KAFKA.start();
        try {
            ToxiproxyClient client = new ToxiproxyClient(TOXIPROXY.getHost(), TOXIPROXY.getControlPort());
            proxy = client.createProxy(KAFKA_ALIAS, "0.0.0.0:" + PROXY_PORT, PROXIED_LISTENER);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    /** Bootstrap address the service should use: the proxy, not Kafka directly. */
    static String bootstrapServers() {
        start();
        return TOXIPROXY.getHost() + ":" + TOXIPROXY.getMappedPort(PROXY_PORT);
    }

    static void healthy() throws IOException {
        proxy.enable();
        if (proxy.toxics().getAll().stream().anyMatch(toxic -> LATENCY_TOXIC.equals(toxic.getName()))) {
            proxy.toxics().get(LATENCY_TOXIC).remove();
        }
    }

    /** Delays every broker response (including metadata) by the given latency. */
    static void slowBroker(long latencyMs) throws IOException {
        healthy();
        proxy.toxics().latency(LATENCY_TOXIC, ToxicDirection.DOWNSTREAM, latencyMs);
    }

    /** Closes existing connections and refuses new ones until {@link #healthy()} is called. */
    static void brokerDown() throws IOException {
        healthy();
        proxy.disable();
    }
}

