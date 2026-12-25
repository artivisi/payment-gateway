package com.artivisi.paymentgateway.service;

import com.artivisi.paymentgateway.dto.ChargeAccountRequest;
import com.artivisi.paymentgateway.dto.ChargeResponse;
import com.artivisi.paymentgateway.dto.CreateChargeRequest;
import com.artivisi.paymentgateway.entity.Charge;
import com.artivisi.paymentgateway.entity.ChargeStatus;
import com.artivisi.paymentgateway.entity.Consumer;
import com.artivisi.paymentgateway.entity.EscrowAccount;
import com.artivisi.paymentgateway.entity.VirtualAccount;
import com.artivisi.paymentgateway.entity.VirtualAccountStatus;
import com.artivisi.paymentgateway.entity.WebhookEventType;
import com.artivisi.paymentgateway.exception.VaNumberBusyException;
import com.artivisi.paymentgateway.exception.InvalidRequestException;
import com.artivisi.paymentgateway.exception.NotFoundException;
import com.artivisi.paymentgateway.repository.ChargeRepository;
import com.artivisi.paymentgateway.repository.EscrowAccountRepository;
import com.artivisi.paymentgateway.repository.VirtualAccountRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Service
public class ChargeService {

    private final ChargeRepository chargeRepository;
    private final VirtualAccountRepository virtualAccountRepository;
    private final EscrowAccountRepository escrowAccountRepository;
    private final VaNumberAllocator vaNumberAllocator;
    private final AuditService auditService;
    private final WebhookService webhookService;
    private final TransactionTemplate transaction;

    /** One charge per consumer reference. Named in V1; a rename there must be a rename here. */
    private static final String UQ_CONSUMER_REFERENCE = "uq_charge_consumer_reference";
    /** One ACTIVE virtual account per escrow and number. */
    private static final String UQ_VA_ACTIVE = "uq_va_escrow_number_active";

    public ChargeService(ChargeRepository chargeRepository,
                         VirtualAccountRepository virtualAccountRepository,
                         EscrowAccountRepository escrowAccountRepository,
                         VaNumberAllocator vaNumberAllocator,
                         AuditService auditService,
                         WebhookService webhookService,
                         PlatformTransactionManager transactionManager) {
        this.transaction = new TransactionTemplate(transactionManager);
        this.chargeRepository = chargeRepository;
        this.virtualAccountRepository = virtualAccountRepository;
        this.escrowAccountRepository = escrowAccountRepository;
        this.vaNumberAllocator = vaNumberAllocator;
        this.auditService = auditService;
        this.webhookService = webhookService;
    }

    /** Result of create: the charge view plus whether it was newly created (vs idempotent hit). */
    public record CreateChargeOutcome(ChargeResponse response, boolean created) {
    }

    /**
     * Create the charge, or answer with the one this consumer reference already names.
     *
     * <p>Not {@code @Transactional} itself: the work runs in a transaction of its own so that
     * losing a race can be answered properly. The checks inside read first and insert after, so
     * two requests arriving together both pass them, and the database's unique constraints decide.
     * The loser's transaction is dead at that point; only outside it can the answer be looked up —
     * the same answer the request would have got a moment later: the existing charge for a repeated
     * reference, or the structured number conflict. Left untranslated it was a 500, to a consumer
     * whose only way to learn which bill holds the number is that conflict.
     *
     * <p>The loser does not always get as far as the constraint. Its charge row is not written
     * until the transaction flushes, so when the winner commits between the loser's two reads, the
     * loser finds no charge under the reference and then finds the number held — by the winner's
     * charge, which is the very one it asked for. A number conflict is therefore only reported
     * once the reference has been looked up again: a request must not be told its own bill is in
     * its way.
     */
    public CreateChargeOutcome create(Consumer consumer, CreateChargeRequest request) {
        try {
            return transaction.execute(status -> createInTransaction(consumer, request));
        } catch (VaNumberBusyException e) {
            return transaction.execute(status -> existingOutcome(consumer, request)).orElseThrow(() -> e);
        } catch (DataIntegrityViolationException e) {
            String constraint = violatedConstraint(e);
            if (UQ_CONSUMER_REFERENCE.equals(constraint) || UQ_VA_ACTIVE.equals(constraint)) {
                Optional<CreateChargeOutcome> existing =
                        transaction.execute(status -> existingOutcome(consumer, request));
                if (existing.isPresent()) {
                    return existing.get();
                }
            }
            if (UQ_VA_ACTIVE.equals(constraint)) {
                throw transaction.execute(status -> holderOfRequestedNumber(consumer, request)).orElseThrow(() -> e);
            }
            throw e;
        }
    }

    private Optional<CreateChargeOutcome> existingOutcome(Consumer consumer, CreateChargeRequest request) {
        return chargeRepository
                .findByConsumerIdAndConsumerReference(consumer.getId(), request.consumerReference())
                .map(charge -> new CreateChargeOutcome(
                        ChargeResponse.from(charge, virtualAccountRepository.findByChargeId(charge.getId())), false));
    }

    /** The conflict for whichever of the requested numbers is held ACTIVE by another charge. */
    private Optional<VaNumberBusyException> holderOfRequestedNumber(Consumer consumer, CreateChargeRequest request) {
        for (ChargeAccountRequest account : request.accounts()) {
            Optional<EscrowAccount> escrow = escrowAccountRepository.findByCode(account.escrowCode());
            if (escrow.isEmpty()) {
                continue;
            }
            VaNumberAllocator.AllocatedNumber allocated =
                    vaNumberAllocator.allocate(escrow.get(), request.payerKey(), request.slotKey());
            Optional<VirtualAccount> held = virtualAccountRepository.findByEscrowAccountIdAndVaNumberAndStatus(
                    escrow.get().getId(), allocated.vaNumber(), VirtualAccountStatus.ACTIVE);
            if (held.isPresent()) {
                return Optional.of(busy(consumer, escrow.get(), allocated, held.get()));
            }
        }
        return Optional.empty();
    }

    /** The name of the constraint the database refused on, or null when it named none. */
    private static String violatedConstraint(DataIntegrityViolationException e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof org.hibernate.exception.ConstraintViolationException violation) {
                return violation.getConstraintName();
            }
        }
        return null;
    }

    private CreateChargeOutcome createInTransaction(Consumer consumer, CreateChargeRequest request) {
        Optional<Charge> existing = chargeRepository
                .findByConsumerIdAndConsumerReference(consumer.getId(), request.consumerReference());
        if (existing.isPresent()) {
            Charge charge = existing.get();
            List<VirtualAccount> vas = virtualAccountRepository.findByChargeId(charge.getId());
            return new CreateChargeOutcome(ChargeResponse.from(charge, vas), false);
        }

        if (request.amount() == null || request.amount().signum() <= 0) {
            throw new InvalidRequestException("amount must be positive");
        }

        Charge charge = new Charge();
        charge.setConsumer(consumer);
        charge.setConsumerReference(request.consumerReference());
        charge.setPayerName(request.payerName());
        charge.setPayerEmail(request.payerEmail());
        charge.setPayerPhone(request.payerPhone());
        charge.setDescription(request.description());
        charge.setBillNumber(request.billNumber());
        charge.setChargeType(request.chargeType());
        charge.setAmount(request.amount());
        charge.setCumulativePaid(BigDecimal.ZERO);
        charge.setStatus(ChargeStatus.ACTIVE);
        charge.setExpiresAt(request.expiresAt());
        Charge savedCharge = chargeRepository.save(charge);

        List<VirtualAccount> vas = new ArrayList<>();
        Set<String> targetedEscrows = new HashSet<>();
        for (ChargeAccountRequest account : request.accounts()) {
            if (!targetedEscrows.add(account.escrowCode())) {
                throw new InvalidRequestException("duplicate escrow in charge: " + account.escrowCode());
            }
            EscrowAccount escrow = escrowAccountRepository.findByCode(account.escrowCode())
                    .orElseThrow(() -> new NotFoundException("escrow not found: " + account.escrowCode()));
            if (!escrow.isEnabled()) {
                throw new InvalidRequestException("escrow is disabled: " + account.escrowCode());
            }
            VaNumberAllocator.AllocatedNumber allocated =
                    vaNumberAllocator.allocate(escrow, request.payerKey(), request.slotKey());
            virtualAccountRepository
                    .findByEscrowAccountIdAndVaNumberAndStatus(escrow.getId(), allocated.vaNumber(),
                            VirtualAccountStatus.ACTIVE)
                    .ifPresent(held -> {
                        throw busy(consumer, escrow, allocated, held);
                    });
            VirtualAccount va = new VirtualAccount();
            va.setCharge(savedCharge);
            va.setEscrowAccount(escrow);
            va.setVaNumber(allocated.vaNumber());
            va.setInterbankVaNumber(allocated.interbankVaNumber());
            va.setStatus(VirtualAccountStatus.ACTIVE);
            vas.add(virtualAccountRepository.save(va));
        }

        auditService.record("CHARGE_CREATED", "Charge", savedCharge.getId(),
                "consumerReference=" + savedCharge.getConsumerReference()
                        + " type=" + savedCharge.getChargeType() + " amount=" + savedCharge.getAmount());
        return new CreateChargeOutcome(ChargeResponse.from(savedCharge, vas), true);
    }

    /**
     * What a consumer needs to resolve a number conflict on its own.
     *
     * <p>The allocated number is in the message because the consumer no longer computes it and
     * otherwise has no way to know which number it collided on. The holding charge's
     * {@code consumerReference} is there too, but only when that charge belongs to the same
     * consumer: it is the key the consumer can act on — supersede that bill, or wait for it to be
     * paid — and this is the only place it can learn it. Another consumer's reference is withheld,
     * because one consumer's bill ids are not another's to read; a conflict across consumers on a
     * shared escrow is an operator's problem, and the escrow and number are enough to report it.
     */
    private static VaNumberBusyException busy(Consumer consumer, EscrowAccount escrow,
                                              VaNumberAllocator.AllocatedNumber allocated, VirtualAccount held) {
        Charge holder = held.getCharge();
        boolean sameConsumer = holder != null && holder.getConsumer() != null
                && holder.getConsumer().getId().equals(consumer.getId());
        return new VaNumberBusyException(escrow.getCode(), allocated.vaNumber(),
                sameConsumer ? holder.getConsumerReference() : null);
    }

    /**
     * The consumer's charge under its row lock — the first thing every change to a charge does.
     * A payment takes the same lock, so the status and paid amount read here are the ones the
     * change is decided on and written against.
     */
    private Charge lockOwn(Consumer consumer, String id) {
        return chargeRepository.lockByIdAndConsumerId(id, consumer.getId())
                .orElseThrow(() -> new NotFoundException("charge not found: " + id));
    }

    @Transactional(readOnly = true)
    public ChargeResponse get(Consumer consumer, String id) {
        Charge charge = chargeRepository.findByIdAndConsumerId(id, consumer.getId())
                .orElseThrow(() -> new NotFoundException("charge not found: " + id));
        return ChargeResponse.from(charge, virtualAccountRepository.findByChargeId(charge.getId()));
    }

    /**
     * Move a charge's deadline, restoring any VA the expiry sweep already retired.
     *
     * <p>Expiry is soft on the charge but not on the VA: {@code ExpiryReaper} sets the VA to EXPIRED,
     * and nothing put it back. Moving {@code expiresAt} forward alone therefore left the charge
     * payable in principle and unreachable in practice — the number answered NOT_FOUND. That gap is
     * not hypothetical: a bill whose due date was corrected upstream after the charge was opened had
     * its VA retired and a real payment refused.
     *
     * <p>Reactivation is refused, loudly, if some other generation now holds the number ACTIVE.
     * Silently leaving the VA retired would hand back a charge that cannot be paid.
     */
    public ChargeResponse extendExpiry(Consumer consumer, String id, java.time.Instant expiresAt) {
        try {
            return transaction.execute(status -> extendExpiryInTransaction(consumer, id, expiresAt));
        } catch (DataIntegrityViolationException e) {
            // The check below found the number free and another charge took it before this one
            // committed. Same refusal as when the check itself finds it taken.
            if (UQ_VA_ACTIVE.equals(violatedConstraint(e))) {
                throw new InvalidRequestException("cannot restore a VA number of charge " + id
                        + ": it became active on another charge");
            }
            throw e;
        }
    }

    private ChargeResponse extendExpiryInTransaction(Consumer consumer, String id, java.time.Instant expiresAt) {
        Charge charge = lockOwn(consumer, id);
        if (charge.getStatus() != ChargeStatus.ACTIVE) {
            throw new InvalidRequestException(
                    "cannot move the deadline of a " + charge.getStatus() + " charge");
        }
        java.time.Instant previous = charge.getExpiresAt();
        charge.setExpiresAt(expiresAt);

        List<VirtualAccount> vas = virtualAccountRepository.findByChargeId(charge.getId());
        int restored = 0;
        if (expiresAt.isAfter(java.time.Instant.now())) {
            for (VirtualAccount va : vas) {
                if (va.getStatus() != VirtualAccountStatus.EXPIRED) {
                    continue;
                }
                virtualAccountRepository
                        .findByEscrowAccountIdAndVaNumberAndStatus(
                                va.getEscrowAccount().getId(), va.getVaNumber(), VirtualAccountStatus.ACTIVE)
                        .ifPresent(active -> {
                            throw new InvalidRequestException("cannot restore vaNumber " + va.getVaNumber()
                                    + ": it is already active on charge " + active.getCharge().getId());
                        });
                va.setStatus(VirtualAccountStatus.ACTIVE);
                virtualAccountRepository.save(va);
                restored++;
            }
        }
        auditService.record("CHARGE_EXPIRY_MOVED", "Charge", charge.getId(),
                "consumerReference=" + charge.getConsumerReference()
                        + " from=" + previous + " to=" + expiresAt + " restoredVas=" + restored);
        return ChargeResponse.from(charge, vas);
    }

    /**
     * Change what the charge is worth from now on. The VA number and the deadline stay; only the
     * figure an inquiry answers moves.
     *
     * <p>Refused on anything but an ACTIVE charge: a paid CLOSED charge has nothing left to price,
     * and a cancelled or expired one is not collectible, so a new amount would be a silent promise
     * the bank never sees. There is no webhook for this — the consumer is the only caller and it
     * already knows; if an operator path is ever added, that path must emit one (see cancel).
     */
    @Transactional
    public ChargeResponse reprice(Consumer consumer, String id, BigDecimal amount) {
        Charge charge = lockOwn(consumer, id);
        if (charge.getStatus() != ChargeStatus.ACTIVE) {
            throw new InvalidRequestException("cannot reprice a " + charge.getStatus() + " charge");
        }
        if (amount == null || amount.signum() <= 0) {
            throw new InvalidRequestException("amount must be greater than zero; got " + amount);
        }
        BigDecimal previous = charge.getAmount();
        charge.setAmount(amount);
        auditService.record("CHARGE_REPRICED", "Charge", charge.getId(),
                "consumerReference=" + charge.getConsumerReference() + " from=" + previous + " to=" + amount);
        return ChargeResponse.from(charge, virtualAccountRepository.findByChargeId(charge.getId()));
    }

    @Transactional
    public ChargeResponse cancel(Consumer consumer, String id) {
        Charge charge = lockOwn(consumer, id);
        if (charge.getStatus() == ChargeStatus.PAID) {
            throw new InvalidRequestException("cannot cancel a paid charge");
        }
        // Already cancelled: a true no-op, not a second cancellation. Consumers retry this call from
        // a durable outbox, so re-recording the audit event and re-emitting the webhook on every
        // retry would bury the one that mattered.
        if (charge.getStatus() == ChargeStatus.CANCELLED) {
            return ChargeResponse.from(charge, virtualAccountRepository.findByChargeId(charge.getId()));
        }
        charge.setStatus(ChargeStatus.CANCELLED);
        List<VirtualAccount> vas = virtualAccountRepository.findByChargeId(charge.getId());
        for (VirtualAccount va : vas) {
            if (va.getStatus() == VirtualAccountStatus.ACTIVE) {
                va.setStatus(VirtualAccountStatus.CANCELLED);
            }
            virtualAccountRepository.save(va);
        }
        auditService.record("CHARGE_CANCELLED", "Charge", charge.getId(),
                "consumerReference=" + charge.getConsumerReference());
        // The consumer's mirror is derived from this event. Emit even when the consumer asked for the
        // cancellation itself — applying an event you caused is idempotent, whereas a caller we did
        // not anticipate (an operator, an ops repair script) leaves the mirror silently stale.
        webhookService.enqueue(charge, null, WebhookEventType.CHARGE_CANCELLED);
        return ChargeResponse.from(charge, vas);
    }
}
