package uk.gov.companieshouse.chskafka.threading.load;

import org.springframework.test.context.TestPropertySource;

/** Baseline: Tomcat's platform thread pool (the current production behaviour). */
@TestPropertySource(properties = "VIRTUAL_THREADS_ENABLED=false")
class PlatformThreadsLoadIT extends AbstractThreadsLoadIT {

    PlatformThreadsLoadIT() {
        super("platform");
    }
}

