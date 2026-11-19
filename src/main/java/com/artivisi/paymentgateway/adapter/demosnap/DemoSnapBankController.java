package com.artivisi.paymentgateway.adapter.demosnap;

import com.artivisi.paymentgateway.adapter.snap.SnapExchange;
import com.artivisi.paymentgateway.adapter.snap.SnapGuard;
import com.artivisi.paymentgateway.adapter.snap.SnapRefusal;
import com.artivisi.paymentgateway.adapter.snap.SnapResponseCode;
import com.artivisi.paymentgateway.adapter.snap.SnapSettings;
import com.artivisi.paymentgateway.adapter.snap.SnapSpec;
import com.artivisi.paymentgateway.adapter.snap.SnapTokenService;
import com.artivisi.paymentgateway.adapter.snap.SnapVa;
import com.artivisi.paymentgateway.adapter.spi.BankAdapter;
import com.artivisi.paymentgateway.adapter.spi.SettingSpec;
import com.artivisi.paymentgateway.dto.InquiryRejection;
import com.artivisi.paymentgateway.dto.InquiryResult;
import com.artivisi.paymentgateway.dto.PaymentRejection;
import com.artivisi.paymentgateway.entity.ChargeType;
import com.artivisi.paymentgateway.entity.EscrowAccount;
import com.artivisi.paymentgateway.entity.HostingModel;
import com.artivisi.paymentgateway.entity.Payment;
import com.artivisi.paymentgateway.entity.SnapAccessToken;
import com.artivisi.paymentgateway.exception.InquiryRejectedException;
import com.artivisi.paymentgateway.exception.InvalidRequestException;
import com.artivisi.paymentgateway.exception.NotFoundException;
import com.artivisi.paymentgateway.exception.PaymentRejectedException;
import com.artivisi.paymentgateway.service.BankCallbackRecorder;
import com.artivisi.paymentgateway.service.InquiryService;
import com.artivisi.paymentgateway.service.PaymentApplicationService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;

/**
 * A SNAP VA adapter for an invented bank: the reference for writing a real one on the engine's SNAP
 * layer ({@code adapter/snap}), and that layer's end-to-end test subject. Nothing here is copied
 * from any bank's specification.
 *
 * <p>What a SNAP adapter still decides for itself, and this one shows:
 * <ul>
 *   <li><b>Which field identifies a payment.</b> SNAP marks several references optional, and a bank
 *       may send them empty. This invented bank guarantees {@code paymentRequestId} unique; a payment
 *       without one is refused, because an empty reference would make every later payment on the
 *       number look like a resend of the first and be acknowledged without being recorded.</li>
 *   <li><b>The bank's code for each refusal reason</b>, in exhaustive switches.</li>
 *   <li><b>How a reused {@code X-EXTERNAL-ID} is answered.</b> This bank resends a notification it saw
 *       no answer to, under the same id, and expects the original answer: {@code REPLAY}.</li>
 *   <li><b>The bank's clock.</b> {@code trxDateTime} is required and parsed, never replaced by ours.</li>
 * </ul>
 */
@RestController
@RequestMapping(DemoSnapBankController.PATH)
public class DemoSnapBankController implements BankAdapter {

    static final String PATH = "/api/bank/demo-snap";
    private static final String PROVIDER = "demo-snap";
    private static final SnapExchange.Policy EXTERNAL_ID_REUSE = SnapExchange.Policy.REPLAY;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final SnapTokenService tokens;
    private final SnapGuard guard;
    private final SnapExchange exchange;
    private final InquiryService inquiryService;
    private final PaymentApplicationService paymentService;
    private final BankCallbackRecorder callbackRecorder;

    public DemoSnapBankController(SnapTokenService tokens, SnapGuard guard, SnapExchange exchange,
                                  InquiryService inquiryService, PaymentApplicationService paymentService,
                                  BankCallbackRecorder callbackRecorder) {
        this.tokens = tokens;
        this.guard = guard;
        this.exchange = exchange;
        this.inquiryService = inquiryService;
        this.paymentService = paymentService;
        this.callbackRecorder = callbackRecorder;
    }

    @Override
    public String provider() {
        return PROVIDER;
    }

    @Override
    public HostingModel hostingModel() {
        return HostingModel.SELF_HOSTED;
    }

    @Override
    public String inboundPath() {
        return PATH;
    }

    /** The SNAP settings and nothing else: the invented bank has no quirks beyond the standard. */
    @Override
    public List<SettingSpec> settings() {
        return SnapSettings.SPECS;
    }

    @SnapSpec("snap.sec.access-token.endpoint")
    @PostMapping(value = "/v1.0/access-token/b2b", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Object> token(@RequestHeader(value = "X-TIMESTAMP", required = false) String timestamp,
                                        @RequestHeader(value = "X-CLIENT-KEY", required = false) String clientKey,
                                        @RequestHeader(value = "X-SIGNATURE", required = false) String signature) {
        try {
            SnapAccessToken token = tokens.issue(PROVIDER, clientKey, timestamp, signature);
            return ResponseEntity.ok(new SnapVa.TokenResponse(
                    SnapResponseCode.of(200, SnapResponseCode.SERVICE_TOKEN, "00"), "Successful",
                    token.getAccessToken(), "Bearer", String.valueOf(SnapTokenService.TTL_SECONDS)));
        } catch (SnapRefusal e) {
            return refused(e.responseCode(SnapResponseCode.SERVICE_TOKEN), e.getMessage());
        }
    }

    @SnapSpec("snap.data.va.inquiry")
    @PostMapping(value = "/v1.0/transfer-va/inquiry", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Object> inquiry(@RequestBody String rawBody, HttpServletRequest http,
                                          SnapGuard.Headers headers) {
        String service = SnapResponseCode.SERVICE_VA_INQUIRY;
        try {
            EscrowAccount escrow = guard.authenticate(PROVIDER, headers, "POST", http.getRequestURI(), rawBody);
            SnapVa.InquiryRequest request = callbackRecorder.record(
                    PROVIDER, http.getRemoteAddr(), rawBody, SnapVa.InquiryRequest.class);
            SnapExchange.Reply reply = exchange.run(escrow, "inquiry", headers.externalId(), rawBody,
                    EXTERNAL_ID_REUSE, 200, () -> {
                        InquiryResult result = inquiryService.inquire(escrow, SnapVa.stripPadding(request.virtualAccountNo()));
                        BigDecimal shown = result.chargeType() == ChargeType.CLOSED
                                ? result.remainingAmount() : result.totalAmount();
                        return new SnapVa.InquiryResponse(SnapResponseCode.of(200, service, "00"), "Successful",
                                new SnapVa.InquiryData(request.partnerServiceId(), request.customerNo(),
                                        request.virtualAccountNo(), result.payerName(), request.inquiryRequestId(),
                                        SnapVa.idr(shown), SnapVa.trxType(result.chargeType()), "00"));
                    });
            return replied(reply);
        } catch (SnapRefusal e) {
            return refused(e.responseCode(service), e.getMessage());
        } catch (InquiryRejectedException e) {
            return refused(inquiryCode(e.reason()), e.getMessage());
        } catch (InvalidRequestException e) {
            return refused(SnapResponseCode.of(400, service, "00"), "Bad Request");
        }
    }

    @SnapSpec("snap.data.va.payment")
    @PostMapping(value = "/v1.0/transfer-va/payment", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Object> payment(@RequestBody String rawBody, HttpServletRequest http,
                                          SnapGuard.Headers headers) {
        String service = SnapResponseCode.SERVICE_VA_PAYMENT;
        try {
            EscrowAccount escrow = guard.authenticate(PROVIDER, headers, "POST", http.getRequestURI(), rawBody);
            SnapVa.PaymentRequest request = callbackRecorder.record(
                    PROVIDER, http.getRemoteAddr(), rawBody, SnapVa.PaymentRequest.class);
            if (request.paymentRequestId() == null || request.paymentRequestId().isBlank()) {
                return refused(SnapResponseCode.of(400, service, "02"), "Invalid Mandatory Field paymentRequestId");
            }
            if (request.paidAmount() == null || request.paidAmount().value() == null) {
                return refused(SnapResponseCode.of(400, service, "02"), "Invalid Mandatory Field paidAmount");
            }
            if (request.trxDateTime() == null) {
                return refused(SnapResponseCode.of(400, service, "02"), "Invalid Mandatory Field trxDateTime");
            }
            Instant paidAt;
            BigDecimal amount;
            try {
                paidAt = OffsetDateTime.parse(request.trxDateTime()).toInstant();
                amount = new BigDecimal(request.paidAmount().value());
            } catch (DateTimeParseException | NumberFormatException e) {
                return refused(SnapResponseCode.of(400, service, "01"), "Invalid Field Format trxDateTime or paidAmount");
            }
            SnapExchange.Reply reply = exchange.run(escrow, "payment", headers.externalId(), rawBody,
                    EXTERNAL_ID_REUSE, 200, () -> {
                        // A resend under a new external id is recognised by core as a replay of the
                        // same paymentRequestId and answered with the recorded payment, same as here.
                        Payment payment = paymentService.apply(escrow, SnapVa.stripPadding(request.virtualAccountNo()),
                                amount, request.paymentRequestId(), paidAt, request.journalNum()).payment();
                        return new SnapVa.PaymentResponse(SnapResponseCode.of(200, service, "00"), "Successful",
                                new SnapVa.PaymentData(request.partnerServiceId(), request.customerNo(),
                                        request.virtualAccountNo(), payment.getCharge().getPayerName(),
                                        request.paymentRequestId(), SnapVa.idr(payment.getAmount()),
                                        request.trxDateTime(), request.referenceNo(), "00"));
                    });
            return replied(reply);
        } catch (SnapRefusal e) {
            return refused(e.responseCode(service), e.getMessage());
        } catch (NotFoundException e) {
            return refused(SnapResponseCode.of(404, service, "12"), e.getMessage());
        } catch (PaymentRejectedException e) {
            return refused(paymentCode(e.reason()), e.getMessage());
        } catch (InvalidRequestException e) {
            return refused(SnapResponseCode.of(400, service, "00"), "Bad Request");
        }
    }

    private static String inquiryCode(InquiryRejection reason) {
        String service = SnapResponseCode.SERVICE_VA_INQUIRY;
        return switch (reason) {
            case VA_NOT_FOUND, VA_RETIRED, CHARGE_CANCELLED -> SnapResponseCode.of(404, service, "12");
            case CHARGE_PAID -> SnapResponseCode.of(404, service, "14");
            case CHARGE_EXPIRED -> SnapResponseCode.of(404, service, "19");
        };
    }

    private static String paymentCode(PaymentRejection reason) {
        String service = SnapResponseCode.SERVICE_VA_PAYMENT;
        return switch (reason) {
            case VA_RETIRED, CHARGE_CANCELLED -> SnapResponseCode.of(404, service, "12");
            case CHARGE_PAID -> SnapResponseCode.of(404, service, "14");
            case CHARGE_EXPIRED -> SnapResponseCode.of(404, service, "19");
            case AMOUNT_MISMATCH, AMOUNT_NOT_POSITIVE -> SnapResponseCode.of(404, service, "13");
        };
    }

    private static ResponseEntity<Object> replied(SnapExchange.Reply reply) {
        return ResponseEntity.status(reply.status()).contentType(MediaType.APPLICATION_JSON)
                .body(JSON.readTree(reply.body()));
    }

    private static ResponseEntity<Object> refused(String code, String message) {
        return ResponseEntity.status(SnapResponseCode.httpStatus(code)).body(new SnapVa.Refusal(code, message));
    }
}
