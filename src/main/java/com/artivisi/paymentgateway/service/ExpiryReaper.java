package com.artivisi.paymentgateway.service;

import com.artivisi.paymentgateway.entity.Charge;
import com.artivisi.paymentgateway.repository.ChargeRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;

/**
 * Scheduled sweep that retires the VAs of charges past their {@code expiresAt}.
 *
 * <p><b>Expiry is soft: the charge keeps its status.</b> Payability is already decided at read time —
 * {@code InquiryService} refuses a charge past {@code expiresAt}, and the payment path refuses it
 * too — so flipping the charge to EXPIRED adds no enforcement. What it does add is data loss: an
 * EXPIRED charge can never afterwards be observed as "eventually paid", which silently biases every
 * collection-aging study against exactly the aged bills such a study exists to measure. It also
 * diverges from the bank adapters this replaces, which derive expiry at read time and leave the
 * bill's own state alone.
 *
 * <p>Extending a deadline is therefore just moving {@code expiresAt} — no status to unwind, and the
 * charge remains payable the moment the new date is in the future.
 *
 * <p>The VA is still retired, because a VA number is a scarce resource that must be free for reuse
 * by the next bill; that is a separate concern from whether the debt is still owed.
 */
@Service
public class ExpiryReaper {

    private static final Logger log = LoggerFactory.getLogger(ExpiryReaper.class);

    private final ChargeRepository chargeRepository;
    private final ExpiredChargeVaRetirer retirer;

    public ExpiryReaper(ChargeRepository chargeRepository, ExpiredChargeVaRetirer retirer) {
        this.chargeRepository = chargeRepository;
        this.retirer = retirer;
    }

    @Scheduled(fixedDelayString = "${gateway.reaper.interval-ms}")
    public void sweep() {
        List<Charge> expired = chargeRepository.findExpired(Instant.now(), ExpiredChargeVaRetirer.EXPIRABLE);
        if (expired.isEmpty()) {
            return;
        }
        log.info("ExpiryReaper: retiring VAs for {} expired charge(s)", expired.size());
        int failed = 0;
        for (Charge charge : expired) {
            try {
                expireOne(charge.getId());
            } catch (RuntimeException e) {
                // One charge that cannot be retired must not hold up the numbers behind it. It is
                // selected again on the next sweep, and says so here every time until it is fixed.
                failed++;
                log.error("ExpiryReaper: could not retire the VAs of charge {}", charge.getId(), e);
            }
        }
        if (failed > 0) {
            log.error("ExpiryReaper: {} of {} expired charge(s) could not be retired", failed, expired.size());
        }
    }

    /** One charge, in its own transaction, re-checked under its lock. See {@link ExpiredChargeVaRetirer}. */
    public void expireOne(String chargeId) {
        retirer.retire(chargeId);
    }
}
