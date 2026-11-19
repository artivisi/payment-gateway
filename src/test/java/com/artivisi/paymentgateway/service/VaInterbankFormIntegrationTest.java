package com.artivisi.paymentgateway.service;

import com.artivisi.paymentgateway.AbstractIntegrationTest;
import com.artivisi.paymentgateway.dto.AppliedPayment;
import com.artivisi.paymentgateway.dto.ChargeAccountRequest;
import com.artivisi.paymentgateway.dto.ConsumerRequest;
import com.artivisi.paymentgateway.dto.CreateChargeRequest;
import com.artivisi.paymentgateway.dto.EscrowAccountRequest;
import com.artivisi.paymentgateway.entity.AuthScheme;
import com.artivisi.paymentgateway.entity.ChargeType;
import com.artivisi.paymentgateway.entity.Consumer;
import com.artivisi.paymentgateway.entity.ConsumerStatus;
import com.artivisi.paymentgateway.entity.EscrowAccount;
import com.artivisi.paymentgateway.entity.EscrowEnvironment;
import com.artivisi.paymentgateway.entity.HostingModel;
import com.artivisi.paymentgateway.entity.PayerPadding;
import com.artivisi.paymentgateway.entity.TransportProtocol;
import com.artivisi.paymentgateway.entity.VaAllocationStrategy;
import com.artivisi.paymentgateway.entity.VirtualAccount;
import com.artivisi.paymentgateway.repository.VirtualAccountRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A payer is given two forms of one VA: the number, and the interbank form used from another bank.
 * Inquiry, payment and reversal accept either, and idempotency holds across both forms and across
 * every generation of a reused number.
 */
class VaInterbankFormIntegrationTest extends AbstractIntegrationTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final String PREFIX = "930";
    private static final String INTERBANK_PREFIX = "88800";
    private static final BigDecimal AMOUNT = new BigDecimal("100000");

    @Autowired EscrowAccountService escrowService;
    @Autowired ConsumerService consumerService;
    @Autowired ChargeService chargeService;
    @Autowired PaymentApplicationService paymentService;
    @Autowired InquiryService inquiryService;
    @Autowired VirtualAccountRepository virtualAccountRepository;

    private Consumer consumer;
    private EscrowAccount escrow;
    private String vaNumber;
    private int n;

    @BeforeEach
    void seed() {
        n = SEQ.incrementAndGet();
        consumer = consumerService.create(new ConsumerRequest(
                "ibf-consumer-" + n, "Academic", "ibf-client-" + n, "secret-" + n,
                "https://hook.example/" + n, ConsumerStatus.ACTIVE));
        escrow = escrow("ibf-" + n, INTERBANK_PREFIX);
        vaNumber = PREFIX + "1" + String.format("%06d", n);
    }

    private EscrowAccount escrow(String code, String interbankPrefix) {
        return escrowService.create(new EscrowAccountRequest(
                code, "demo", HostingModel.SELF_HOSTED, TransportProtocol.REST_JSON,
                AuthScheme.PROPRIETARY, EscrowEnvironment.SANDBOX, null, null, null, null, null, null, null, null,
                "930900111", "Operator Settlement", "93099", PREFIX, 10, null, null, null,
                VaAllocationStrategy.PAYER_ENCODED, 1, PayerPadding.LEFT, interbankPrefix, java.util.Map.of()));
    }

    private void createCharge(EscrowAccount target, String number, String reference) {
        chargeService.create(consumer, new CreateChargeRequest(
                reference, "Student", null, null, ChargeType.CLOSED, AMOUNT, null,
                List.of(new ChargeAccountRequest(target.getCode())), null, null,
                payerKeyOf(PREFIX, number), slotKeyOf(PREFIX, number)));
    }

    @Test
    void inquiryAnswersTheSameChargeInEitherForm() {
        createCharge(escrow, vaNumber, "ibf-ref-" + n);

        var byNumber = inquiryService.inquire(escrow, vaNumber);
        var byInterbank = inquiryService.inquire(escrow, INTERBANK_PREFIX + vaNumber);

        assertThat(byInterbank.remainingAmount()).isEqualByComparingTo(AMOUNT);
        assertThat(byInterbank.payerName()).isEqualTo(byNumber.payerName());
    }

    @Test
    void aPaymentInOneFormIsAReplayInTheOther() {
        createCharge(escrow, vaNumber, "ibf-ref-" + n);

        AppliedPayment first = paymentService.apply(escrow, INTERBANK_PREFIX + vaNumber, AMOUNT, "IBF-R1", Instant.now());
        AppliedPayment resent = paymentService.apply(escrow, vaNumber, AMOUNT, "IBF-R1", Instant.now());

        assertThat(first.replayed()).isFalse();
        assertThat(first.payment().getVirtualAccount().getVaNumber()).isEqualTo(vaNumber);
        assertThat(resent.replayed()).isTrue();
        assertThat(resent.payment().getId()).isEqualTo(first.payment().getId());
    }

    @Test
    void aReplayInTheInterbankFormFindsAnOlderGenerationThatNeverStoredOne() {
        createCharge(escrow, vaNumber, "ibf-ref-" + n + "-old");
        AppliedPayment old = paymentService.apply(escrow, vaNumber, AMOUNT, "IBF-OLD", Instant.now());
        // A generation allocated before the gateway stored the interbank form.
        VirtualAccount oldVa = virtualAccountRepository.findById(old.payment().getVirtualAccount().getId()).orElseThrow();
        oldVa.setInterbankVaNumber(null);
        virtualAccountRepository.save(oldVa);

        createCharge(escrow, vaNumber, "ibf-ref-" + n + "-new");

        AppliedPayment resent = paymentService.apply(escrow, INTERBANK_PREFIX + vaNumber, AMOUNT, "IBF-OLD", Instant.now());
        assertThat(resent.replayed()).isTrue();
        assertThat(resent.payment().getId()).isEqualTo(old.payment().getId());
    }

    @Test
    void aNumberThatIsOneVasNumberAndAnothersInterbankFormIsRefused() {
        createCharge(escrow, vaNumber, "ibf-ref-" + n + "-a");
        String other = PREFIX + "2" + String.format("%06d", n);
        createCharge(escrow, other, "ibf-ref-" + n + "-b");
        // Corrupt the layout: the other VA's interbank form collides with this VA's number.
        VirtualAccount otherVa = virtualAccountRepository
                .findByEscrowAccountIdAndVaNumberOrderByCreatedAtDesc(escrow.getId(), other).getFirst();
        otherVa.setInterbankVaNumber(vaNumber);
        virtualAccountRepository.save(otherVa);

        assertThatThrownBy(() -> inquiryService.inquire(escrow, vaNumber))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(escrow.getCode())
                .hasMessageContaining("more than one VA number");
        assertThatThrownBy(() -> paymentService.apply(escrow, vaNumber, AMOUNT, "IBF-X", Instant.now()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void anEmptyInterbankPrefixMakesBothFormsTheSameNumber() {
        EscrowAccount plain = escrow("ibf-plain-" + n, "");
        createCharge(plain, vaNumber, "ibf-ref-" + n + "-plain");

        assertThat(inquiryService.inquire(plain, vaNumber).remainingAmount()).isEqualByComparingTo(AMOUNT);
        assertThat(paymentService.apply(plain, vaNumber, AMOUNT, "IBF-P1", Instant.now()).replayed()).isFalse();
    }

    @Test
    void aReversalInTheInterbankFormFindsThePayment() {
        createCharge(escrow, vaNumber, "ibf-ref-" + n);
        Instant paidAt = Instant.now();
        AppliedPayment paid = paymentService.apply(escrow, vaNumber, AMOUNT, "IBF-REV", paidAt);

        var reversed = paymentService.reverse(escrow, INTERBANK_PREFIX + vaNumber, "IBF-REV", AMOUNT,
                paidAt.plusSeconds(10));

        assertThat(reversed.getId()).isEqualTo(paid.payment().getId());
    }
}
