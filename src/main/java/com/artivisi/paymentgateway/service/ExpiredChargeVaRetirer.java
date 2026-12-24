package com.artivisi.paymentgateway.service;

import com.artivisi.paymentgateway.entity.Charge;
import com.artivisi.paymentgateway.entity.ChargeStatus;
import com.artivisi.paymentgateway.entity.VirtualAccount;
import com.artivisi.paymentgateway.entity.VirtualAccountStatus;
import com.artivisi.paymentgateway.repository.ChargeRepository;
import com.artivisi.paymentgateway.repository.VirtualAccountRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

/**
 * Retires one expired charge's VAs, in one transaction.
 *
 * <p>A bean of its own so that the transaction exists: {@link ExpiryReaper} used to call a
 * {@code @Transactional} method on itself, which goes round the proxy, so each VA update and the
 * audit row committed separately.
 *
 * <p>The sweep hands over an id it selected earlier. Between that selection and this call the
 * consumer may have moved the deadline or cancelled the charge, and a payment may have settled it,
 * so nothing the sweep saw is trusted: the charge is locked and both its status and its deadline
 * are read again. Retiring on the earlier reading left a charge with a future deadline and no VA,
 * which the sweep never selects again and no payer can reach.
 */
@Service
public class ExpiredChargeVaRetirer {

    static final List<ChargeStatus> EXPIRABLE = List.of(ChargeStatus.ACTIVE);

    private final ChargeRepository chargeRepository;
    private final VirtualAccountRepository virtualAccountRepository;
    private final AuditService auditService;

    public ExpiredChargeVaRetirer(ChargeRepository chargeRepository,
                                  VirtualAccountRepository virtualAccountRepository,
                                  AuditService auditService) {
        this.chargeRepository = chargeRepository;
        this.virtualAccountRepository = virtualAccountRepository;
        this.auditService = auditService;
    }

    @Transactional
    public void retire(String chargeId) {
        Charge charge = chargeRepository.lockById(chargeId).orElse(null);
        if (charge == null || !EXPIRABLE.contains(charge.getStatus())) {
            return;
        }
        if (charge.getExpiresAt() == null || charge.getExpiresAt().isAfter(Instant.now())) {
            return;
        }
        List<VirtualAccount> vas = virtualAccountRepository.findByChargeId(chargeId);
        int retired = 0;
        for (VirtualAccount va : vas) {
            if (va.getStatus() == VirtualAccountStatus.ACTIVE) {
                va.setStatus(VirtualAccountStatus.EXPIRED);
                virtualAccountRepository.save(va);
                retired++;
            }
        }
        // An audit event records a state change; a sweep that retired nothing did not make one.
        // Writing it unconditionally is what let a repeating no-op bury the log (see
        // ChargeRepository#findExpired), and an audit trail nobody can read is not a control.
        if (retired == 0) {
            return;
        }
        // Deliberately NOT charge.setStatus(EXPIRED) — see ExpiryReaper. The debt is still owed and
        // still reportable; it simply cannot be collected on this VA any more.
        auditService.recordAs("system", "CHARGE_VA_RETIRED_ON_EXPIRY", "Charge", chargeId,
                "retiredVas=" + retired
                        + " consumerReference=" + charge.getConsumerReference()
                        + " expiresAt=" + charge.getExpiresAt()
                        + " chargeStatus=" + charge.getStatus() + " (unchanged)");
    }
}
