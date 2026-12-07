package uk.gov.companieshouse.chskafka.threading.load;

import jakarta.servlet.Filter;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Counts requests currently being processed by the server and remembers the peak.
 *
 * <p>Used instead of thread metrics, which don't count virtual threads.
 */
@TestConfiguration
class InFlightRequestsConfig {

    private static final AtomicInteger IN_FLIGHT = new AtomicInteger();
    private static final AtomicInteger PEAK = new AtomicInteger();

    @Bean
    Filter inFlightRequestsFilter() {
        return (request, response, chain) -> {
            PEAK.accumulateAndGet(IN_FLIGHT.incrementAndGet(), Math::max);
            try {
                chain.doFilter(request, response);
            } finally {
                IN_FLIGHT.decrementAndGet();
            }
        };
    }

    static void resetPeak() {
        PEAK.set(IN_FLIGHT.get());
    }

    static int peak() {
        return PEAK.get();
    }
}

