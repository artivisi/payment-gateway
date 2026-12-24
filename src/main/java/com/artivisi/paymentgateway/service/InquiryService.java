package com.artivisi.paymentgateway.service;

import com.artivisi.paymentgateway.dto.InquiryRejection;
import com.artivisi.paymentgateway.dto.InquiryResult;
import com.artivisi.paymentgateway.entity.Charge;
import com.artivisi.paymentgateway.entity.ChargeStatus;
import com.artivisi.paymentgateway.entity.EscrowAccount;
import com.artivisi.paymentgateway.entity.VirtualAccount;
import com.artivisi.paymentgateway.entity.VirtualAccountStatus;
import com.artivisi.paymentgateway.exception.InquiryRejectedException;
import com.artivisi.paymentgateway.exception.NotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * Resolves a VA inquiry for an escrow (the bank-&gt;gateway path). Anything not currently
 * payable surfaces as {@link InquiryRejectedException} carrying an {@link InquiryRejection}, which
 * adapters map to their bank's codes. It is a {@link NotFoundException}, so an adapter that answers
 * every refusal alike needs no reason at all.
 *
 * <p>The exception messages are part of what some adapters send their bank verbatim. Change them
 * only as a deliberate wire change.
 */
@Service
public class InquiryService {

    private final VaNumberResolver vaNumberResolver;

    public InquiryService(VaNumberResolver vaNumberResolver) {
        this.vaNumberResolver = vaNumberResolver;
    }

    @Transactional(readOnly = true)
    public InquiryResult inquire(EscrowAccount escrow, String vaNumber) {
        // Numbers are reusable: prefer the ACTIVE generation; a retired-only number is not payable.
        // Either form the payer was given: the VA number or its interbank form.
        List<VirtualAccount> generations = vaNumberResolver.generations(escrow, vaNumber);
        if (generations.isEmpty()) {
            throw new InquiryRejectedException(InquiryRejection.VA_NOT_FOUND, "VA not found: " + vaNumber);
        }
        VirtualAccount va = generations.stream()
                .filter(g -> g.getStatus() == VirtualAccountStatus.ACTIVE)
                .findFirst()
                .orElseThrow(() -> new InquiryRejectedException(
                        retiredReason(generations.getFirst().getCharge()), "VA not active: " + vaNumber));
        Charge charge = va.getCharge();
        if (charge.getStatus() == ChargeStatus.CANCELLED
                || charge.getStatus() == ChargeStatus.PAID
                || charge.getStatus() == ChargeStatus.EXPIRED) {
            throw new InquiryRejectedException(statusReason(charge.getStatus()), "charge not payable: " + vaNumber);
        }
        if (isPastExpiry(charge)) {
            throw new InquiryRejectedException(InquiryRejection.CHARGE_EXPIRED, "charge expired: " + vaNumber);
        }
        // Decided here once, so that no adapter derives it: an OPEN charge is offered at its
        // nominal amount for as long as it stands and has nothing "remaining"; a CLOSED one is
        // offered at what is still owed.
        BigDecimal remaining = switch (charge.getChargeType()) {
            case CLOSED -> charge.getAmount().subtract(charge.getCumulativePaid());
            case OPEN -> null;
        };
        BigDecimal payable = remaining == null ? charge.getAmount() : remaining;
        return new InquiryResult(vaNumber, charge.getBillNumber(), charge.getPayerName(),
                charge.getDescription(), charge.getChargeType(), charge.getAmount(), remaining,
                charge.getCumulativePaid(), payable);
    }

    /**
     * Why a number with no ACTIVE generation is not payable, judged by the newest generation's
     * charge: a VA retired because a sibling settled the charge is "paid" to the payer, not "retired".
     */
    private static InquiryRejection retiredReason(Charge newest) {
        if (newest.getStatus() == ChargeStatus.PAID) {
            return InquiryRejection.CHARGE_PAID;
        }
        if (newest.getStatus() == ChargeStatus.CANCELLED) {
            return InquiryRejection.CHARGE_CANCELLED;
        }
        if (newest.getStatus() == ChargeStatus.EXPIRED || isPastExpiry(newest)) {
            return InquiryRejection.CHARGE_EXPIRED;
        }
        return InquiryRejection.VA_RETIRED;
    }

    private static InquiryRejection statusReason(ChargeStatus status) {
        return switch (status) {
            case PAID -> InquiryRejection.CHARGE_PAID;
            case CANCELLED -> InquiryRejection.CHARGE_CANCELLED;
            case EXPIRED -> InquiryRejection.CHARGE_EXPIRED;
            default -> throw new IllegalStateException("charge status " + status + " is payable");
        };
    }

    private static boolean isPastExpiry(Charge charge) {
        return charge.getExpiresAt() != null && Instant.now().isAfter(charge.getExpiresAt());
    }
}
