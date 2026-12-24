package com.artivisi.paymentgateway.service;

import com.artivisi.paymentgateway.dto.AppliedPayment;
import com.artivisi.paymentgateway.dto.PaymentRejection;
import com.artivisi.paymentgateway.entity.Charge;
import com.artivisi.paymentgateway.entity.ChargeStatus;
import com.artivisi.paymentgateway.entity.EscrowAccount;
import com.artivisi.paymentgateway.entity.Payment;
import com.artivisi.paymentgateway.entity.PaymentStatus;
import com.artivisi.paymentgateway.entity.VirtualAccount;
import com.artivisi.paymentgateway.entity.VirtualAccountStatus;
import com.artivisi.paymentgateway.entity.WebhookEventType;
import com.artivisi.paymentgateway.exception.InvalidPaymentException;
import com.artivisi.paymentgateway.exception.PaymentRejectedException;
import com.artivisi.paymentgateway.exception.NotFoundException;
import com.artivisi.paymentgateway.repository.ChargeRepository;
import com.artivisi.paymentgateway.repository.PaymentRepository;
import com.artivisi.paymentgateway.config.ReversalProperties;
import com.artivisi.paymentgateway.repository.VirtualAccountRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Applies a received payment to a charge. The charge row is pessimistically locked so
 * concurrent payments across sibling banks are serialized. Owns the single-debt invariant:
 * shared cumulative, first-paid-cancels-siblings, fail-loud on overpayment/mismatch.
 *
 * <p>Adapters call {@link #apply} on a bank payment notification. Phase 1 drives it directly.
 */
@Service
public class PaymentApplicationService {

    private final VirtualAccountRepository virtualAccountRepository;
    private static final Logger log = LoggerFactory.getLogger(PaymentApplicationService.class);

    private final ChargeRepository chargeRepository;
    private final PaymentRepository paymentRepository;
    private final WebhookService webhookService;
    private final ReversalProperties reversalProperties;
    private final AuditService auditService;
    private final VaNumberResolver vaNumberResolver;
    private final EntityManager entityManager;

    public PaymentApplicationService(VirtualAccountRepository virtualAccountRepository,
                                     ChargeRepository chargeRepository,
                                     PaymentRepository paymentRepository,
                                     WebhookService webhookService,
                                     ReversalProperties reversalProperties,
                                     AuditService auditService,
                                     VaNumberResolver vaNumberResolver,
                                     EntityManager entityManager) {
        this.entityManager = entityManager;
        this.virtualAccountRepository = virtualAccountRepository;
        this.chargeRepository = chargeRepository;
        this.paymentRepository = paymentRepository;
        this.webhookService = webhookService;
        this.reversalProperties = reversalProperties;
        this.auditService = auditService;
        this.vaNumberResolver = vaNumberResolver;
    }

    @Transactional
    public AppliedPayment apply(EscrowAccount escrow, String vaNumber, BigDecimal amount,
                                String bankReference, Instant transactionTime) {
        return apply(escrow, vaNumber, amount, bankReference, transactionTime, null);
    }

    /**
     * Apply a payment, recording the bank's own bookkeeping reference alongside it.
     *
     * <p>{@code bankJournalNumber} is null wherever the bank did not send one — a payment recovered
     * from a settlement file, or an adapter whose notification carries no equivalent. It is never
     * derived from anything else: a reference we invented would be worse than none, because its whole
     * purpose is to be quoted back to the bank.
     *
     * <p>Annotated in its own right, not only on the five-argument delegate: adapters call this one
     * directly, and without it the payment ran outside a transaction. The adapter tests caught that
     * immediately — every payment and reversal failed with "No active transaction" while inquiries,
     * which take a different path, went on passing.
     */
    @Transactional
    public AppliedPayment apply(EscrowAccount escrow, String vaNumber, BigDecimal amount,
                                String bankReference, Instant transactionTime, String bankJournalNumber) {
        return apply(escrow, vaNumber, amount, bankReference, transactionTime, bankJournalNumber, false);
    }

    /**
     * Apply a payment found in a settlement file, judged as of when the payer paid.
     *
     * <p>Recovery always runs late. A payment the bank took before the charge's deadline turns up
     * in the next day's file, by which time the deadline has passed and the sweep has retired the
     * VA; judged by the clock at recovery, every such payment was refused. Here the deadline is
     * compared with {@code transactionTime}, and a VA the sweep retired is no obstacle.
     *
     * <p>Only for recovery, where an operator chose to act on the bank's file. A live notification
     * keeps being judged by when it arrives ({@link #apply}): its timestamp is whatever the bank
     * sent, and trusting it there would let any late notification through.
     *
     * <p>Refused when the number has since gone to another charge that did not exist when the
     * payer paid. The newer charge is not what was paid, and applying the payment to it — which
     * is what happened before this method existed — settles a bill with someone else's money.
     */
    @Transactional
    public AppliedPayment applyRecovered(EscrowAccount escrow, String vaNumber, BigDecimal amount,
                                         String bankReference, Instant transactionTime) {
        if (transactionTime == null) {
            throw new IllegalArgumentException("a recovered payment needs the time the payer paid");
        }
        return apply(escrow, vaNumber, amount, bankReference, transactionTime, null, true);
    }

    private AppliedPayment apply(EscrowAccount escrow, String vaNumber, BigDecimal amount, String bankReference,
                                 Instant transactionTime, String bankJournalNumber, boolean asOfTransactionTime) {
        // Numbers are reusable: several generations may exist, at most one ACTIVE. The bank may send
        // either form the payer was given.
        List<VirtualAccount> generations = vaNumberResolver.generations(escrow, vaNumber);
        if (generations.isEmpty()) {
            throw new NotFoundException("VA not found in escrow " + escrow.getCode() + ": " + vaNumber);
        }

        // Idempotency: a replayed notification (against any generation) returns the recorded payment.
        Optional<Payment> alreadyRecorded = findByReference(generations, bankReference);
        if (alreadyRecorded.isPresent()) {
            return new AppliedPayment(alreadyRecorded.get(), true);
        }

        // Prefer the ACTIVE generation; otherwise the newest one carries the failure semantics
        // (paid/cancelled/expired) reported back to the bank.
        VirtualAccount va = generations.stream()
                .filter(g -> g.getStatus() == VirtualAccountStatus.ACTIVE)
                .findFirst()
                .orElse(generations.getFirst());

        // Pessimistic lock on the charge serializes sibling payments.
        Charge charge = chargeRepository.lockById(va.getCharge().getId())
                .orElseThrow(() -> new NotFoundException("charge not found for VA " + vaNumber));

        // Idempotency, again — now under the lock. The scan above runs before the lock is held, so
        // a duplicate delivery of the SAME notification (the bank retrying, or a mirrored copy of
        // the same callback) can commit in between: both scans miss, one wins the lock, and the
        // loser would otherwise report "already paid" for a payment the gateway did record.
        // READ_COMMITTED gives each statement a fresh snapshot, so the winner's row is visible here.
        Optional<Payment> recordedWhileWaiting = findByReference(generations, bankReference);
        if (recordedWhileWaiting.isPresent()) {
            return new AppliedPayment(recordedWhileWaiting.get(), true);
        }

        // The messages below reach some banks verbatim; the reason is what adapters decide on.
        if (amount == null || amount.signum() <= 0) {
            throw new PaymentRejectedException(PaymentRejection.AMOUNT_NOT_POSITIVE,
                    "payment amount must be positive");
        }
        if (charge.getStatus() == ChargeStatus.CANCELLED) {
            throw new PaymentRejectedException(PaymentRejection.CHARGE_CANCELLED, "charge is cancelled");
        }
        if (asOfTransactionTime && generations.size() > 1 && charge.getCreatedAt().isAfter(transactionTime)) {
            throw new PaymentRejectedException(PaymentRejection.VA_RETIRED,
                    "VA number was reissued after this payment: charge " + charge.getId()
                            + " now holding it did not exist at " + transactionTime);
        }
        Instant judgedAt = asOfTransactionTime ? transactionTime : Instant.now();
        if (charge.getStatus() == ChargeStatus.EXPIRED
                || (charge.getExpiresAt() != null && judgedAt.isAfter(charge.getExpiresAt()))) {
            throw new PaymentRejectedException(PaymentRejection.CHARGE_EXPIRED, "charge has expired");
        }
        // Past this point a recovered payment was made in time, so a VA the sweep retired since
        // is only the sweep having done its job; the number is still this charge's, or the
        // reissue check above would have refused.
        boolean retiredBySweepAfterPayment = asOfTransactionTime && va.getStatus() == VirtualAccountStatus.EXPIRED;
        if (!retiredBySweepAfterPayment && (va.getStatus() == VirtualAccountStatus.CANCELLED
                || va.getStatus() == VirtualAccountStatus.EXPIRED)) {
            // A VA retired because a sibling settled the charge is a paid charge to the payer.
            PaymentRejection reason = charge.getStatus() == ChargeStatus.PAID
                    ? PaymentRejection.CHARGE_PAID : PaymentRejection.VA_RETIRED;
            throw new PaymentRejectedException(reason, "virtual account is " + va.getStatus());
        }

        switch (charge.getChargeType()) {
            case CLOSED -> applyClosed(charge, va, amount);
            case OPEN -> applyOpen(charge, amount);
        }

        Payment payment = new Payment();
        payment.setVirtualAccount(va);
        payment.setCharge(charge);
        payment.setAmount(amount);
        payment.setBankReference(bankReference);
        payment.setBankJournalNumber(bankJournalNumber);
        payment.setTransactionTime(transactionTime);
        payment.setStatus(PaymentStatus.ACCEPTED);
        Payment saved = paymentRepository.save(payment);

        // Transactional outbox: enqueue notifications atomically with the payment.
        webhookService.enqueue(charge, saved, WebhookEventType.PAYMENT_RECEIVED);
        if (charge.getStatus() == ChargeStatus.PAID) {
            webhookService.enqueue(charge, saved, WebhookEventType.CHARGE_PAID);
        }
        auditService.record("PAYMENT_APPLIED", "Payment", saved.getId(),
                "va=" + vaNumber + " amount=" + amount + " ref=" + bankReference);
        return new AppliedPayment(saved, false);
    }

    /**
     * Reverses a previously accepted payment within the configured window. Subtracts from the
     * shared cumulative and re-opens the charge; if the payment had settled the charge (siblings
     * cancelled), reactivates the siblings. Idempotent if the payment is already reversed.
     */
    @Transactional
    public Payment reverse(EscrowAccount escrow, String vaNumber, String bankReference,
                           BigDecimal amount, Instant reversalTime) {
        // The referenced payment may sit on any generation of a reused number.
        List<VirtualAccount> generations = vaNumberResolver.generations(escrow, vaNumber);
        if (generations.isEmpty()) {
            throw new NotFoundException("VA not found in escrow " + escrow.getCode() + ": " + vaNumber);
        }
        Payment payment = findByReference(generations, bankReference)
                .orElseThrow(() -> new NotFoundException(
                        "no payment to reverse for reference " + bankReference));

        // The lock first, then the payment read again under it. The lookup above ran before the
        // lock, so a second copy of this reversal can commit in between: both see ACCEPTED, the
        // loser waits here, and without the second read it would subtract the amount again and
        // tell the consumer about a reversal that had already happened.
        //
        // Both are refreshed, not looked up: finding the payment has already brought its charge
        // into this persistence context, and a query for a row the context holds hands back the
        // copy it holds. refresh reads the row again, here with the row lock.
        Charge charge = payment.getCharge();
        entityManager.refresh(charge, LockModeType.PESSIMISTIC_WRITE);
        entityManager.refresh(payment);

        if (payment.getStatus() == PaymentStatus.REVERSED) {
            return payment;
        }
        if (amount != null && payment.getAmount().compareTo(amount) != 0) {
            throw new InvalidPaymentException(
                    "reversal amount " + amount + " does not match payment " + payment.getAmount());
        }
        long minutesElapsed = Duration.between(payment.getTransactionTime(), reversalTime).toMinutes();
        if (minutesElapsed > reversalProperties.windowMinutes()) {
            throw new InvalidPaymentException("reversal window of "
                    + reversalProperties.windowMinutes() + " minutes exceeded");
        }
        if (charge.getStatus() == ChargeStatus.CANCELLED) {
            throw new InvalidPaymentException("charge is cancelled");
        }

        boolean settledByThisPayment = charge.getStatus() == ChargeStatus.PAID;
        payment.setStatus(PaymentStatus.REVERSED);
        charge.setCumulativePaid(charge.getCumulativePaid().subtract(payment.getAmount()));
        // A CLOSED charge reverses to zero; an OPEN charge never left ACTIVE. Neither has a partial state.
        charge.setStatus(ChargeStatus.ACTIVE);
        List<String> notRestored = new ArrayList<>();
        if (settledByThisPayment) {
            for (VirtualAccount sibling : virtualAccountRepository.findByChargeId(charge.getId())) {
                if (sibling.getStatus() != VirtualAccountStatus.PAID
                        && sibling.getStatus() != VirtualAccountStatus.CANCELLED) {
                    continue;
                }
                // A paid bill's number is free, and the next bill for the same payer may have
                // taken it already. It cannot be handed back here: one ACTIVE generation per number
                // is what lets an inquiry mean one bill. The reversal is applied regardless — the
                // money did go back — and the charge is left unpaid without this number, which is
                // said in the audit trail and the log so someone reissues or cancels it.
                Optional<VirtualAccount> holder = virtualAccountRepository.findByEscrowAccountIdAndVaNumberAndStatus(
                        sibling.getEscrowAccount().getId(), sibling.getVaNumber(), VirtualAccountStatus.ACTIVE);
                if (holder.isPresent()) {
                    notRestored.add(sibling.getVaNumber() + " (now charge " + holder.get().getCharge().getId() + ")");
                    continue;
                }
                sibling.setStatus(VirtualAccountStatus.ACTIVE);
                virtualAccountRepository.save(sibling);
            }
        }

        Payment reversed = paymentRepository.save(payment);
        webhookService.enqueue(charge, reversed, WebhookEventType.PAYMENT_REVERSED);
        auditService.record("PAYMENT_REVERSED", "Payment", reversed.getId(),
                "va=" + vaNumber + " amount=" + reversed.getAmount() + " ref=" + bankReference);
        if (!notRestored.isEmpty()) {
            log.error("Reversal of payment {} left charge {} unpaid with VA number(s) it could not get back,"
                    + " because each has been issued to a newer charge: {}", reversed.getId(), charge.getId(), notRestored);
            auditService.record("REVERSAL_VA_NOT_RESTORED", "Charge", charge.getId(),
                    "payment=" + reversed.getId() + " consumerReference=" + charge.getConsumerReference()
                            + " notRestored=" + notRestored);
        }
        return reversed;
    }

    /** The payment for this bank reference, on whichever generation of a reused number carries it. */
    private Optional<Payment> findByReference(List<VirtualAccount> generations, String bankReference) {
        return generations.stream()
                .map(g -> paymentRepository.findByVirtualAccountIdAndBankReference(g.getId(), bankReference))
                .flatMap(Optional::stream)
                .findFirst();
    }

    private void applyClosed(Charge charge, VirtualAccount paidVa, BigDecimal amount) {
        if (charge.getStatus() == ChargeStatus.PAID) {
            throw new PaymentRejectedException(PaymentRejection.CHARGE_PAID,
                    "charge already paid (duplicate/overpayment)");
        }
        if (amount.compareTo(charge.getAmount()) != 0) {
            throw new PaymentRejectedException(PaymentRejection.AMOUNT_MISMATCH,
                    "CLOSED charge requires exact amount " + charge.getAmount() + "; got " + amount);
        }
        charge.setCumulativePaid(amount);
        charge.setStatus(ChargeStatus.PAID);
        settleAndCancelSiblings(charge, paidVa);
    }

    private void applyOpen(Charge charge, BigDecimal amount) {
        // Persistent, free amount, repeated payments: accumulate, never auto-complete, keep siblings open.
        charge.setCumulativePaid(charge.getCumulativePaid().add(amount));
    }

    private void settleAndCancelSiblings(Charge charge, VirtualAccount paidVa) {
        for (VirtualAccount sibling : virtualAccountRepository.findByChargeId(charge.getId())) {
            if (sibling.getId().equals(paidVa.getId())) {
                sibling.setStatus(VirtualAccountStatus.PAID);
            } else if (sibling.getStatus() == VirtualAccountStatus.ACTIVE) {
                sibling.setStatus(VirtualAccountStatus.CANCELLED);
            }
            virtualAccountRepository.save(sibling);
        }
    }
}
