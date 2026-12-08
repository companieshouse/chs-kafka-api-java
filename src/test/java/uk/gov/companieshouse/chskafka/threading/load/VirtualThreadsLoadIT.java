package uk.gov.companieshouse.chskafka.threading.load;

import org.springframework.test.context.TestPropertySource;

/** Candidate: one virtual thread per request. */
@TestPropertySource(properties = "VIRTUAL_THREADS_ENABLED=true")
class VirtualThreadsLoadIT extends AbstractThreadsLoadIT {

    VirtualThreadsLoadIT() {
        super("virtual");
    }
}

