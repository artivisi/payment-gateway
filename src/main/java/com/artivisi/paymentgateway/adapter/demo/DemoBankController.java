package com.artivisi.paymentgateway.adapter.demo;

import com.artivisi.paymentgateway.adapter.spi.BankAdapter;
import com.artivisi.paymentgateway.adapter.spi.CallbackShape;
import com.artivisi.paymentgateway.adapter.spi.SettingSpec;
import com.artivisi.paymentgateway.dto.AppliedPayment;
import com.artivisi.paymentgateway.dto.InquiryRejection;
import com.artivisi.paymentgateway.dto.InquiryResult;
import com.artivisi.paymentgateway.dto.PaymentRejection;
import com.artivisi.paymentgateway.entity.EscrowAccount;
import com.artivisi.paymentgateway.entity.HostingModel;
import com.artivisi.paymentgateway.entity.Payment;
import com.artivisi.paymentgateway.exception.InquiryRejectedException;
import com.artivisi.paymentgateway.exception.NotFoundException;
import com.artivisi.paymentgateway.exception.PaymentRejectedException;
import com.artivisi.paymentgateway.service.BankCallbackRecorder;
import com.artivisi.paymentgateway.service.EscrowResolver;
import com.artivisi.paymentgateway.service.InquiryService;
import com.artivisi.paymentgateway.service.PaymentApplicationService;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Set;
import java.util.Locale;

/**
 * A complete adapter for an invented bank, and the only one this repository ships.
 *
 * <p>It exists so the engine can be read, tested and demonstrated end to end without publishing any
 * bank's integration specification. Everything a real adapter must get right is here, and each is
 * a lesson paid for in production:
 *
 * <ul>
 *   <li><b>Record the raw message before parsing it, and where it came from.</b> A typed binding
 *       silently discards every field it does not model, and a field nobody modelled is exactly the
 *       one finance asks about later. The source address is the one the allowlist checked; the
 *       proxy log that also has it rotates long before anyone disputes a payment.</li>
 *   <li><b>Authenticate before doing anything.</b> Resolve the escrow first, because the shared
 *       secret lives on it, then check the signature; an adapter that acts first and checks after is
 *       an open payment endpoint.</li>
 *   <li><b>Answer in the bank's vocabulary, never in ours.</b> Core refuses with a reason
 *       ({@link InquiryRejection}, {@link PaymentRejection}); the bank's switch understands response
 *       codes. Map every reason in an exhaustive {@code switch}, with no {@code default}, so a reason
 *       added to core breaks the adapter's build instead of reaching the bank as the wrong code.
 *       Letting an exception escape as an HTTP 500 tells the terminal nothing and usually makes it
 *       retry.</li>
 *   <li><b>Answer a replay the way the bank expects "already received".</b> Core reports a
 *       notification whose reference it has already recorded as {@link AppliedPayment#replayed()}.
 *       This bank expects the original success again, with the original payment reference: a bank
 *       retries when it did not see our answer, and a refusal would read as "not received".</li>
 *   <li><b>Parse the bank's clock, and refuse what you cannot parse.</b> The settlement file is
 *       matched on the bank's own transaction time, so substituting our own arrival time quietly
 *       misfiles payments around midnight and month end.</li>
 * </ul>
 *
 * <p>What it does not show is the {@code BANK_HOSTED} half — creating and cancelling a VA at the
 * bank — because the engine does not implement it yet either. Inventing a demonstration of an
 * unimplemented path would be the one kind of documentation worse than none.
 */
@RestController
@RequestMapping(DemoBankController.PATH)
public class DemoBankController implements BankAdapter {

    private static final Logger log = LoggerFactory.getLogger(DemoBankController.class);

    static final String PATH = "/api/bank/demo";
    private static final String PROVIDER = "demo";
    private static final ZoneId ZONE = ZoneId.of("Asia/Jakarta");
    private static final DateTimeFormatter TIMESTAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    private final EscrowResolver escrowResolver;
    private final InquiryService inquiryService;
    private final PaymentApplicationService paymentApplicationService;
    /** This bank signs in the body; its account number and transaction id index the record. */
    private static final CallbackShape CALLBACK_SHAPE =
            new CallbackShape(Set.of("signature"), "action", "accountNumber", "transactionId");

    private final BankCallbackRecorder callbackRecorder;

    public DemoBankController(EscrowResolver escrowResolver, InquiryService inquiryService,
                              PaymentApplicationService paymentApplicationService,
                              BankCallbackRecorder callbackRecorder) {
        this.escrowResolver = escrowResolver;
        this.inquiryService = inquiryService;
        this.paymentApplicationService = paymentApplicationService;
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

    /** The invented bank signs with the escrow's client secret; it reads nothing adapter-specific. */
    @Override
    public List<SettingSpec> settings() {
        return List.of();
    }

    @PostMapping
    public DemoBankMessages.Response handle(@RequestBody String rawBody, HttpServletRequest http) {
        DemoBankMessages.Request request = callbackRecorder.record(
                PROVIDER, http.getRemoteAddr(), rawBody, DemoBankMessages.Request.class, CALLBACK_SHAPE);

        EscrowAccount escrow;
        try {
            escrow = escrowResolver.resolveForVaNumber(PROVIDER, request.accountNumber());
        } catch (NotFoundException e) {
            return DemoBankMessages.Response.error(DemoBankMessages.Code.UNKNOWN_ACCOUNT, e.getMessage());
        }
        if (escrow.getClientSecret() == null || escrow.getClientSecret().isBlank()) {
            // Refused like any bad signature, and said out loud here: the bank cannot fix this,
            // the operator has to record the secret the bank signs with.
            log.error("Demo bank escrow {} has no client secret: every callback for it is refused"
                    + " until one is recorded", escrow.getCode());
        }
        if (!DemoBankSignature.matches(request, escrow.getClientSecret())) {
            return DemoBankMessages.Response.error(
                    DemoBankMessages.Code.INVALID_SIGNATURE, "Invalid signature");
        }

        String action = request.action() == null ? "" : request.action().toLowerCase(Locale.ROOT);
        return switch (action) {
            case "inquiry" -> inquiry(escrow, request);
            case "payment" -> payment(escrow, request);
            default -> DemoBankMessages.Response.error(
                    DemoBankMessages.Code.UNKNOWN_ACTION, "Unknown action: " + action);
        };
    }

    private DemoBankMessages.Response inquiry(EscrowAccount escrow, DemoBankMessages.Request request) {
        try {
            InquiryResult result = inquiryService.inquire(escrow, request.accountNumber());
            return new DemoBankMessages.Response(DemoBankMessages.Code.OK, "OK",
                    result.vaNumber(), result.billNumber(), result.payerName(), result.description(),
                    result.totalAmount(), result.remainingAmount(), null);
        } catch (InquiryRejectedException e) {
            return DemoBankMessages.Response.error(inquiryCode(e.reason()), e.getMessage());
        }
    }

    private static String inquiryCode(InquiryRejection reason) {
        return switch (reason) {
            case VA_NOT_FOUND, VA_RETIRED, CHARGE_CANCELLED -> DemoBankMessages.Code.UNKNOWN_ACCOUNT;
            case CHARGE_PAID -> DemoBankMessages.Code.ALREADY_PAID;
            case CHARGE_EXPIRED -> DemoBankMessages.Code.EXPIRED;
        };
    }

    private static String paymentCode(PaymentRejection reason) {
        return switch (reason) {
            case VA_RETIRED, CHARGE_CANCELLED -> DemoBankMessages.Code.UNKNOWN_ACCOUNT;
            case CHARGE_PAID -> DemoBankMessages.Code.ALREADY_PAID;
            case CHARGE_EXPIRED -> DemoBankMessages.Code.EXPIRED;
            case AMOUNT_MISMATCH, AMOUNT_NOT_POSITIVE -> DemoBankMessages.Code.INVALID_AMOUNT;
        };
    }

    private DemoBankMessages.Response payment(EscrowAccount escrow, DemoBankMessages.Request request) {
        // Absence is checked, not caught: a missing field is an ordinary thing for a bank to send, and
        // catching the NullPointerException it would cause hides real ones from the code underneath.
        if (request.transactionTime() == null || request.amount() == null) {
            return DemoBankMessages.Response.error(DemoBankMessages.Code.INVALID_AMOUNT,
                    "transactionTime and amount are both required for a payment");
        }
        Instant transactionTime;
        try {
            transactionTime = LocalDateTime.parse(request.transactionTime(), TIMESTAMP)
                    .atZone(ZONE).toInstant();
        } catch (DateTimeParseException e) {
            return DemoBankMessages.Response.error(DemoBankMessages.Code.INVALID_AMOUNT,
                    "transactionTime must be yyyyMMddHHmmss: " + request.transactionTime());
        }
        BigDecimal amount;
        try {
            amount = new BigDecimal(request.amount());
        } catch (NumberFormatException e) {
            return DemoBankMessages.Response.error(DemoBankMessages.Code.INVALID_AMOUNT,
                    "amount is not a number: " + request.amount());
        }
        try {
            // A replay gets the same answer as the first delivery: payment is the recorded one.
            Payment payment = paymentApplicationService.apply(escrow, request.accountNumber(), amount,
                    request.transactionId(), transactionTime).payment();
            return new DemoBankMessages.Response(DemoBankMessages.Code.OK, "OK",
                    request.accountNumber(), payment.getCharge().getBillNumber(),
                    payment.getCharge().getPayerName(), payment.getCharge().getDescription(),
                    payment.getCharge().getAmount(),
                    payment.getCharge().getAmount().subtract(payment.getCharge().getCumulativePaid()),
                    payment.getId());
        } catch (NotFoundException e) {
            return DemoBankMessages.Response.error(DemoBankMessages.Code.UNKNOWN_ACCOUNT, e.getMessage());
        } catch (PaymentRejectedException e) {
            return DemoBankMessages.Response.error(paymentCode(e.reason()), e.getMessage());
        }
    }
}
