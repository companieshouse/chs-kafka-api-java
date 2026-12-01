package uk.gov.companieshouse.chskafka.strikeoffpartnerobjectionsprocessed;

import static uk.gov.companieshouse.chskafka.Application.LOGGER;

import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import uk.gov.companieshouse.api.chskafka.ProcessedStrikeOffPartnerObjection;
import uk.gov.companieshouse.chskafka.common.Controller;
import uk.gov.companieshouse.chskafka.common.Service;
import uk.gov.companieshouse.chskafka.common.logging.DataMapHolder;
import uk.gov.companieshouse.strikeoff.partner.objections.StrikeOffPartnerObjectionsProcessed;

@RestController
public class StrikeOffPartnerObjectionsProcessedController implements Controller<ProcessedStrikeOffPartnerObjection> {

    private final Service<ProcessedStrikeOffPartnerObjection, StrikeOffPartnerObjectionsProcessed> service;

    public StrikeOffPartnerObjectionsProcessedController(Service<ProcessedStrikeOffPartnerObjection, StrikeOffPartnerObjectionsProcessed> service) {
        this.service = service;
    }

    @PostMapping(value = "/private/strike-off-partner-objections-processed", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> processRequest(@Valid @RequestBody ProcessedStrikeOffPartnerObjection request) {
        DataMapHolder.get()
                .companyNumber(request.getCompanyNumber())
                .requestId(request.getStrikeOffEventId());
        LOGGER.info("Received Objection processed event", DataMapHolder.getLogMap());
        service.processAndPublish(request);
        return ResponseEntity.status(HttpStatus.CREATED).build();
    }
}