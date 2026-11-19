package com.artivisi.paymentgateway.service;

import com.artivisi.paymentgateway.entity.EscrowAccount;
import com.artivisi.paymentgateway.entity.VirtualAccount;
import com.artivisi.paymentgateway.repository.VirtualAccountRepository;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Finds every generation of the number a bank sent, in whichever form the payer used.
 *
 * <p>A payer is given two forms of one VA: the number itself, and the interbank form used from
 * another bank. A bank may forward either. The resolver works out which VA number the input refers
 * to, then returns all generations of <em>that</em> number, newest first. Matching on the interbank
 * form alone would miss generations created before the gateway stored it, and the idempotency check
 * must see every generation of a reused number.
 *
 * <p>An input that is one VA's number and a different VA's interbank form is a layout error in the
 * escrow, not a choice, and is refused.
 */
@Component
public class VaNumberResolver {

    private final VirtualAccountRepository virtualAccountRepository;

    public VaNumberResolver(VirtualAccountRepository virtualAccountRepository) {
        this.virtualAccountRepository = virtualAccountRepository;
    }

    /** All generations of the referenced number, newest first; empty when neither form matches. */
    public List<VirtualAccount> generations(EscrowAccount escrow, String number) {
        List<VirtualAccount> matches = virtualAccountRepository.findByEitherForm(escrow.getId(), number);
        Set<String> vaNumbers = new HashSet<>();
        for (VirtualAccount va : matches) {
            vaNumbers.add(va.getVaNumber());
        }
        if (vaNumbers.size() > 1) {
            throw new IllegalStateException("escrow " + escrow.getCode() + ": " + number
                    + " matches more than one VA number " + vaNumbers
                    + " across the VA and interbank forms; the escrow's layout overlaps itself");
        }
        if (vaNumbers.isEmpty() || vaNumbers.contains(number)) {
            // Matched as the VA number itself: every generation of it is already here.
            return matches;
        }
        // Matched only as an interbank form. Generations allocated before the interbank form was
        // stored carry none, so fetch them by the number it resolved to.
        return virtualAccountRepository.findByEscrowAccountIdAndVaNumberOrderByCreatedAtDesc(
                escrow.getId(), vaNumbers.iterator().next());
    }
}
