package com.artivisi.paymentgateway.service;

import com.artivisi.paymentgateway.AbstractIntegrationTest;
import com.artivisi.paymentgateway.dto.ChargeAccountRequest;
import com.artivisi.paymentgateway.dto.ConsumerRequest;
import com.artivisi.paymentgateway.dto.CreateChargeRequest;
import com.artivisi.paymentgateway.dto.EscrowAccountRequest;
import com.artivisi.paymentgateway.dto.AppliedPayment;
import com.artivisi.paymentgateway.entity.AuthScheme;
import com.artivisi.paymentgateway.dto.AppliedPayment;
import com.artivisi.paymentgateway.entity.Charge;
import com.artivisi.paymentgateway.dto.AppliedPayment;
import com.artivisi.paymentgateway.entity.ChargeStatus;
import com.artivisi.paymentgateway.dto.AppliedPayment;
import com.artivisi.paymentgateway.entity.ChargeType;
import com.artivisi.paymentgateway.dto.AppliedPayment;
import com.artivisi.paymentgateway.entity.Consumer;
import com.artivisi.paymentgateway.dto.AppliedPayment;
import com.artivisi.paymentgateway.entity.ConsumerStatus;
import com.artivisi.paymentgateway.dto.AppliedPayment;
import com.artivisi.paymentgateway.entity.EscrowAccount;
import com.artivisi.paymentgateway.dto.AppliedPayment;
import com.artivisi.paymentgateway.entity.EscrowEnvironment;
import com.artivisi.paymentgateway.dto.AppliedPayment;
import com.artivisi.paymentgateway.entity.HostingModel;
import com.artivisi.paymentgateway.dto.AppliedPayment;
import com.artivisi.paymentgateway.entity.PayerPadding;
import com.artivisi.paymentgateway.dto.AppliedPayment;
import com.artivisi.paymentgateway.entity.Payment;
import com.artivisi.paymentgateway.dto.AppliedPayment;
import com.artivisi.paymentgateway.entity.PaymentStatus;
import com.artivisi.paymentgateway.dto.AppliedPayment;
import com.artivisi.paymentgateway.entity.TransportProtocol;
import com.artivisi.paymentgateway.dto.AppliedPayment;
import com.artivisi.paymentgateway.entity.VaAllocationStrategy;
import com.artivisi.paymentgateway.dto.AppliedPayment;
import com.artivisi.paymentgateway.entity.VirtualAccountStatus;
import com.artivisi.paymentgateway.exception.InvalidPaymentException;
import com.artivisi.paymentgateway.repository.ChargeRepository;
import com.artivisi.paymentgateway.repository.PaymentRepository;
import com.artivisi.paymentgateway.repository.VirtualAccountRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Races concurrent bank notifications against the single-debt invariant. The pessimistic lock on
 * the charge must serialize sibling payments: exactly one full payment settles a CLOSED charge,
 * concurrent partials never lose an update, and a replayed notification never double-counts.
 */
class PaymentConcurrencyIntegrationTest extends AbstractIntegrationTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired EscrowAccountService escrowService;
    @Autowired ConsumerService consumerService;
    @Autowired ChargeService chargeService;
    @Autowired PaymentApplicationService paymentService;
    @Autowired ChargeRepository chargeRepository;
    @Autowired VirtualAccountRepository virtualAccountRepository;
    @Autowired PaymentRepository paymentRepository;

    private Consumer consumer;
    private EscrowAccount primary;
    private EscrowAccount altEscrow;
    private String primaryVa;
    private String altVa;
    private String payerKey;
    private String slotKey;

    private static EscrowAccountRequest escrowRequest(String code, String vaPrefix) {
        return new EscrowAccountRequest(code, "demo", HostingModel.SELF_HOSTED, TransportProtocol.REST_JSON,
                AuthScheme.PROPRIETARY, EscrowEnvironment.SANDBOX, null, null, null, null, null, null, null, null,
                "910900111", "Operator Settlement", "91099", vaPrefix, 10, null, null, null,
                VaAllocationStrategy.PAYER_ENCODED, 1, PayerPadding.RIGHT, "", java.util.Map.of());
    }

    @BeforeEach
    void seed() {
        int n = SEQ.incrementAndGet();
        consumer = consumerService.create(new ConsumerRequest(
                "race-consumer-" + n, "Academic", "race-client-" + n, "secret-" + n,
                "https://hook.example/" + n, ConsumerStatus.ACTIVE));
        primary = escrowService.create(escrowRequest("race-demo-" + n, "910"));
        altEscrow = escrowService.create(escrowRequest("race-altEscrow-" + n, "915"));
        // One payer, one slot, two banks: the gateway composes a number per escrow, each in
        // that escrow's own layout. The consumer never sees either layout.
        payerKey = String.format("%06d", n);
        slotKey = "0";
        primaryVa = "910" + slotKey + payerKey;
        altVa = "915" + slotKey + payerKey;
    }

    private Charge createCharge(ChargeType type, BigDecimal amount) {
        var outcome = chargeService.create(consumer, new CreateChargeRequest(
                "race-ref-" + SEQ.get(), "Student", null, null, type, amount, null,
                List.of(new ChargeAccountRequest(primary.getCode()),
                        new ChargeAccountRequest(altEscrow.getCode())), null, null,
                payerKey, slotKey));
        return chargeRepository.findById(outcome.response().id()).orElseThrow();
    }

    private record Outcome(Payment payment, RuntimeException error) {
    }

    /** Runs the calls on their own threads, released simultaneously, and collects each outcome. */
    private List<Outcome> race(List<Callable<Payment>> calls) throws Exception {
        CountDownLatch ready = new CountDownLatch(calls.size());
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(calls.size());
        try {
            List<Future<Outcome>> futures = new ArrayList<>();
            for (Callable<Payment> call : calls) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    try {
                        return new Outcome(call.call(), null);
                    } catch (RuntimeException e) {
                        return new Outcome(null, e);
                    }
                }));
            }
            ready.await();
            start.countDown();
            List<Outcome> outcomes = new ArrayList<>();
            for (Future<Outcome> future : futures) {
                outcomes.add(future.get());
            }
            return outcomes;
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void closed_simultaneousFullPaymentsAtTwoBanks_exactlyOneSettles() throws Exception {
        BigDecimal amount = new BigDecimal("1000000");
        Charge charge = createCharge(ChargeType.CLOSED, amount);

        List<Outcome> outcomes = race(List.of(
                () -> paymentService.apply(primary, primaryVa, amount, "RACE-the primary escrow-1", Instant.now()).payment(),
                () -> paymentService.apply(altEscrow, altVa, amount, "RACE-the sibling escrow-1", Instant.now()).payment()));

        assertThat(outcomes).filteredOn(o -> o.payment() != null).hasSize(1);
        assertThat(outcomes).filteredOn(o -> o.error() != null).singleElement()
                .satisfies(o -> assertThat(o.error()).isInstanceOf(InvalidPaymentException.class));

        Charge reloaded = chargeRepository.findById(charge.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(ChargeStatus.PAID);
        assertThat(reloaded.getCumulativePaid()).isEqualByComparingTo(amount);
        assertThat(paymentRepository.findByChargeIdWithVa(charge.getId()))
                .hasSize(1)
                .allSatisfy(p -> assertThat(p.getStatus()).isEqualTo(PaymentStatus.ACCEPTED));
    }

    @Test
    void closed_replayRacingItself_neverDoubleCounts() throws Exception {
        BigDecimal amount = new BigDecimal("1000000");
        Charge charge = createCharge(ChargeType.CLOSED, amount);

        Callable<Payment> replay =
                () -> paymentService.apply(primary, primaryVa, amount, "RACE-REPLAY-1", Instant.now()).payment();
        List<Outcome> outcomes = race(List.of(replay, replay));

        // BOTH deliveries must answer with the recorded payment. Rejecting the loser as
        // "already paid" is what the bank sees when it retries a notification it already sent.
        assertThat(outcomes).allSatisfy(o -> assertThat(o.error()).isNull());
        assertThat(outcomes).extracting(o -> o.payment().getId()).containsOnly(
                outcomes.getFirst().payment().getId());

        Charge reloaded = chargeRepository.findById(charge.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(ChargeStatus.PAID);
        assertThat(reloaded.getCumulativePaid()).isEqualByComparingTo(amount);
        assertThat(paymentRepository.findByChargeIdWithVa(charge.getId())).hasSize(1);
    }

    @Test
    void open_replayRacingItself_bothAnswerWithTheRecordedPayment() throws Exception {
        Charge charge = createCharge(ChargeType.OPEN, new BigDecimal("100000"));

        Callable<Payment> replay =
                () -> paymentService.apply(primary, primaryVa, new BigDecimal("50000"), "RACE-REPLAY-2", Instant.now()).payment();
        List<Outcome> outcomes = race(List.of(replay, replay));

        // OPEN accumulates without an already-paid guard, so before the under-lock idempotency
        // re-check the loser reached the insert and died on the (VA, bankReference) constraint.
        assertThat(outcomes).allSatisfy(o -> assertThat(o.error()).isNull());
        assertThat(outcomes).extracting(o -> o.payment().getId()).containsOnly(
                outcomes.getFirst().payment().getId());

        Charge reloaded = chargeRepository.findById(charge.getId()).orElseThrow();
        assertThat(reloaded.getCumulativePaid()).isEqualByComparingTo("50000");
        assertThat(paymentRepository.findByChargeIdWithVa(charge.getId())).hasSize(1);
    }

    @Test
    void closed_bankRetriesAfterSettlement_answersWithTheRecordedPayment() throws Exception {
        BigDecimal amount = new BigDecimal("1000000");
        Charge charge = createCharge(ChargeType.CLOSED, amount);

        // The sequential case: the primary escrow re-sends a notification hours after the charge settled. It must
        // still answer 00 with the recorded payment, not 13 "already paid".
        AppliedPayment first = paymentService.apply(primary, primaryVa, amount, "RETRY-1", Instant.now());
        AppliedPayment retry = paymentService.apply(primary, primaryVa, amount, "RETRY-1", Instant.now());

        assertThat(first.replayed()).isFalse();
        assertThat(retry.replayed()).isTrue();
        assertThat(retry.payment().getId()).isEqualTo(first.payment().getId());
        Charge reloaded = chargeRepository.findById(charge.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(ChargeStatus.PAID);
        assertThat(reloaded.getCumulativePaid()).isEqualByComparingTo(amount);
        assertThat(paymentRepository.findByChargeIdWithVa(charge.getId())).hasSize(1);
    }
}
