package uk.gov.companieshouse.chskafka.threading;

import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.companieshouse.chskafka.threading.RequestThreadCaptureConfig.handlingThreadForRequestOn;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(RequestThreadCaptureConfig.class)
class VirtualThreadsDisabledByDefaultIT {

    @Value("${local.server.port}")
    private int port;

    @Test
    void shouldHandleRequestsOnPlatformThreadsByDefault() throws Exception {
        Thread handlingThread = handlingThreadForRequestOn(port);

        assertThat(handlingThread).isNotNull();
        assertThat(handlingThread.isVirtual()).isFalse();
    }
}

