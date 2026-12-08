package uk.gov.companieshouse.chskafka.threading;

import jakarta.servlet.Filter;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Records the thread that Tomcat used to handle the most recent HTTP request,
 * so tests can check whether requests run on virtual or platform threads.
 */
@TestConfiguration
class RequestThreadCaptureConfig {

    static final AtomicReference<Thread> LAST_REQUEST_THREAD = new AtomicReference<>();

    @Bean
    Filter requestThreadCaptureFilter() {
        return (request, response, chain) -> {
            LAST_REQUEST_THREAD.set(Thread.currentThread());
            chain.doFilter(request, response);
        };
    }

    /**
     * Sends a real HTTP request through Tomcat (MockMvc would bypass it) and
     * returns the thread that handled it.
     */
    static Thread handlingThreadForRequestOn(int port) throws IOException, InterruptedException {
        LAST_REQUEST_THREAD.set(null);
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/healthcheck"))
                    .GET()
                    .build();
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() != 200) {
                throw new IllegalStateException("Unexpected healthcheck status: " + response.statusCode());
            }
        }
        return LAST_REQUEST_THREAD.get();
    }
}

