package com.artivisi.paymentgateway.adapter.spi;

import com.artivisi.paymentgateway.dto.SettlementAmountBasis;
import com.artivisi.paymentgateway.dto.SettlementCredit;
import com.artivisi.paymentgateway.entity.EscrowAccount;

import java.time.LocalDate;
import java.util.List;

/**
 * A bank's own transaction list, fetched by the gateway instead of uploaded by an operator.
 *
 * <p>Optional, and separate from {@link BankAdapter}: most banks offer nothing to fetch. An adapter
 * that has one publishes it as a second bean under the same provider, and declares any credentials it
 * needs in {@link BankAdapter#settings()}.
 */
public interface SettlementSource {

    /** The value of {@code EscrowAccount.provider} this source serves. */
    String provider();

    /** What the amounts it returns measure. */
    SettlementAmountBasis amountBasis();

    /**
     * Every credit the bank lists for one calendar day in Asia/Jakarta.
     *
     * <p>Returns the complete list or throws. An empty list means the bank answered that there were
     * none; a missing credential, a refused login or a truncated answer must be an exception, because
     * reconciliation cannot tell a short list from a bank that did not settle. The exception message
     * is stored and shown to operators, so it must carry no credential or token.
     *
     * <p>Must bound its own waiting: set connect and read timeouts on every call it makes. The
     * caller abandons a fetch after {@code gateway.reconciliation.pull.fetch-timeout-seconds} and
     * interrupts its thread, but only the source can release the connection it is waiting on.
     */
    List<SettlementCredit> fetch(EscrowAccount escrow, LocalDate period);
}
