package com.artivisi.paymentgateway.web;

import com.artivisi.paymentgateway.dto.ChargeResponse;
import com.artivisi.paymentgateway.dto.CreateChargeRequest;
import com.artivisi.paymentgateway.dto.ExtendChargeRequest;
import com.artivisi.paymentgateway.dto.RepriceChargeRequest;
import com.artivisi.paymentgateway.entity.Consumer;
import com.artivisi.paymentgateway.service.ChargeService;
import com.artivisi.paymentgateway.service.ConsumerAuthService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Consumer-facing charge API. Authenticated with {@code X-Client-Id} / {@code X-Client-Secret}.
 */
@RestController
@RequestMapping("/api/charges")
public class ChargeController {

    private static final String CLIENT_ID_HEADER = "X-Client-Id";
    private static final String CLIENT_SECRET_HEADER = "X-Client-Secret";

    private final ChargeService chargeService;
    private final ConsumerAuthService consumerAuthService;

    public ChargeController(ChargeService chargeService, ConsumerAuthService consumerAuthService) {
        this.chargeService = chargeService;
        this.consumerAuthService = consumerAuthService;
    }

    @PostMapping
    public ResponseEntity<ChargeResponse> create(
            @RequestHeader(value = CLIENT_ID_HEADER, required = false) String clientId,
            @RequestHeader(value = CLIENT_SECRET_HEADER, required = false) String clientSecret,
            @Valid @RequestBody CreateChargeRequest request) {
        Consumer consumer = consumerAuthService.authenticate(clientId, clientSecret);
        ChargeService.CreateChargeOutcome outcome = chargeService.create(consumer, request);
        HttpStatus status = outcome.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).body(outcome.response());
    }

    @GetMapping("/{id}")
    public ChargeResponse get(
            @RequestHeader(value = CLIENT_ID_HEADER, required = false) String clientId,
            @RequestHeader(value = CLIENT_SECRET_HEADER, required = false) String clientSecret,
            @PathVariable String id) {
        Consumer consumer = consumerAuthService.authenticate(clientId, clientSecret);
        return chargeService.get(consumer, id);
    }

    @PostMapping("/{id}/cancel")
    public ChargeResponse cancel(
            @RequestHeader(value = CLIENT_ID_HEADER, required = false) String clientId,
            @RequestHeader(value = CLIENT_SECRET_HEADER, required = false) String clientSecret,
            @PathVariable String id) {
        Consumer consumer = consumerAuthService.authenticate(clientId, clientSecret);
        return chargeService.cancel(consumer, id);
    }

    /** Move the deadline of an open charge, restoring a VA the expiry sweep already retired. */
    @PostMapping("/{id}/extend")
    public ChargeResponse extend(
            @RequestHeader(value = CLIENT_ID_HEADER, required = false) String clientId,
            @RequestHeader(value = CLIENT_SECRET_HEADER, required = false) String clientSecret,
            @PathVariable String id,
            @Valid @RequestBody ExtendChargeRequest request) {
        Consumer consumer = consumerAuthService.authenticate(clientId, clientSecret);
        return chargeService.extendExpiry(consumer, id, request.expiresAt());
    }

    /** Change the amount an open charge answers on inquiry; the VA number and deadline stay. */
    @PostMapping("/{id}/reprice")
    public ChargeResponse reprice(
            @RequestHeader(value = CLIENT_ID_HEADER, required = false) String clientId,
            @RequestHeader(value = CLIENT_SECRET_HEADER, required = false) String clientSecret,
            @PathVariable String id,
            @Valid @RequestBody RepriceChargeRequest request) {
        Consumer consumer = consumerAuthService.authenticate(clientId, clientSecret);
        return chargeService.reprice(consumer, id, request.amount());
    }

    /**
     * Two requests changed the same charge at once and this one lost. Nothing was written; the
     * caller repeats the request and it is decided on the state the other one left.
     *
     * <p>Declared here and not in the shared advice on purpose: that advice also answers bank
     * callbacks, and what a bank is told when a notification fails is its adapter's to decide.
     */
    @org.springframework.web.bind.annotation.ExceptionHandler(org.springframework.dao.OptimisticLockingFailureException.class)
    public ProblemDetail handleConcurrentChange(org.springframework.dao.OptimisticLockingFailureException e) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
                "the charge was changed by another request at the same time; nothing was written, retry");
        problem.setProperty("code", "CONCURRENT_CHANGE");
        return problem;
    }
}
