package com.artivisi.paymentgateway.service;

import com.artivisi.paymentgateway.AbstractIntegrationTest;
import com.artivisi.paymentgateway.dto.ChargeAccountRequest;
import com.artivisi.paymentgateway.dto.ConsumerRequest;
import com.artivisi.paymentgateway.dto.CreateChargeRequest;
import com.artivisi.paymentgateway.dto.EscrowAccountRequest;
import com.artivisi.paymentgateway.entity.AuthScheme;
import com.artivisi.paymentgateway.entity.Charge;
import com.artivisi.paymentgateway.entity.ChargeStatus;
import com.artivisi.paymentgateway.entity.ChargeType;
import com.artivisi.paymentgateway.entity.Consumer;
import com.artivisi.paymentgateway.entity.ConsumerStatus;
import com.artivisi.paymentgateway.entity.EscrowAccount;
import com.artivisi.paymentgateway.entity.EscrowEnvironment;
import com.artivisi.paymentgateway.entity.HostingModel;
import com.artivisi.paymentgateway.entity.PayerPadding;
import com.artivisi.paymentgateway.entity.PaymentStatus;
import com.artivisi.paymentgateway.entity.TransportProtocol;
import com.artivisi.paymentgateway.entity.VaAllocationStrategy;
import com.artivisi.paymentgateway.entity.VirtualAccountStatus;
import com.artivisi.paymentgateway.entity.WebhookEventType;
import com.artivisi.paymentgateway.exception.InvalidRequestException;
import com.artivisi.paymentgateway.exception.VaNumberBusyException;
import com.artivisi.paymentgateway.repository.ChargeRepository;
import com.artivisi.paymentgateway.repository.PaymentRepository;
import com.artivisi.paymentgateway.repository.VirtualAccountRepository;
import com.artivisi.paymentgateway.repository.WebhookDeliveryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Everything that changes a charge, raced against a payment for it and against itself.
 *
 * <p>The payment path has always taken a row lock on the charge. These tests are about the callers
 * that did not: a cancel, a reprice or a deadline change that read the charge before a payment
 * committed and wrote it back afterwards put the charge's old state over the payment's.
 */
class ChargeRaceIntegrationTest extends AbstractIntegrationTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final BigDecimal AMOUNT = new BigDecimal("750000");

    @Autowired EscrowAccountService escrowService;
    @Autowired ConsumerService consumerService;
    @Autowired ChargeService chargeService;
    @Autowired PaymentApplicationService paymentService;
    @Autowired ExpiryReaper reaper;
    @Autowired ChargeRepository chargeRepository;
    @Autowired VirtualAccountRepository virtualAccountRepository;
    @Autowired PaymentRepository paymentRepository;
    @Autowired WebhookDeliveryRepository webhookDeliveryRepository;
    @Autowired PlatformTransactionManager transactionManager;

    private Consumer consumer;
    private EscrowAccount escrow;
    private String vaNumber;
    private int n;

    @BeforeEach
    void seed() {
        n = SEQ.incrementAndGet();
        consumer = consumerService.create(new ConsumerRequest(
                "chargerace-consumer-" + n, "Academic", "chargerace-client-" + n, "secret-" + n,
                "https://hook.example/chargerace-" + n, ConsumerStatus.ACTIVE));
        escrow = escrowService.create(new EscrowAccountRequest("chargerace-" + n, "demo",
                HostingModel.SELF_HOSTED, TransportProtocol.REST_JSON, AuthScheme.PROPRIETARY,
                EscrowEnvironment.SANDBOX, null, null, null, null, null, null, null, null,
                "930900111", "Operator Settlement", "93099", "930", 10, null, null, null,
                VaAllocationStrategy.PAYER_ENCODED, 1, PayerPadding.RIGHT, "", java.util.Map.of()));
        vaNumber = "9300" + String.format("%06d", n);
    }

    private CreateChargeRequest request(String reference, Instant expiresAt) {
        return new CreateChargeRequest(reference, "Student", null, null, ChargeType.CLOSED, AMOUNT, expiresAt,
                List.of(new ChargeAccountRequest(escrow.getCode())), null, null,
                payerKeyOf("930", vaNumber), slotKeyOf("930", vaNumber));
    }

    private String createCharge() {
        return chargeService.create(consumer, request("chargerace-ref-" + n, null)).response().id();
    }

    private Charge reload(String chargeId) {
        return chargeRepository.findById(chargeId).orElseThrow();
    }

    /**
     * Runs {@code first} inside a transaction that is held open while {@code second} runs into it,
     * then lets {@code first} commit. Returns what {@code second} threw, or null.
     *
     * <p>The pause is what makes the race a certainty and not a matter of luck: by the time the
     * first transaction commits, the second has either read the state from before it, or is
     * waiting for it.
     */
    private Throwable whileUncommitted(Runnable first, Callable<?> second) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch firstDidItsWork = new CountDownLatch(1);
            CountDownLatch letFirstCommit = new CountDownLatch(1);
            Future<?> firstResult = pool.submit(() ->
                    new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                        first.run();
                        firstDidItsWork.countDown();
                        try {
                            letFirstCommit.await(30, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(e);
                        }
                    }));
            assertThat(firstDidItsWork.await(30, TimeUnit.SECONDS)).isTrue();
            Future<?> secondResult = pool.submit(second);
            Thread.sleep(1000);
            letFirstCommit.countDown();
            firstResult.get(30, TimeUnit.SECONDS);
            try {
                secondResult.get(30, TimeUnit.SECONDS);
                return null;
            } catch (ExecutionException e) {
                return e.getCause();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private void assertPaidInFull(String chargeId) {
        Charge charge = reload(chargeId);
        assertThat(charge.getStatus()).isEqualTo(ChargeStatus.PAID);
        assertThat(charge.getCumulativePaid()).isEqualByComparingTo(AMOUNT);
        assertThat(virtualAccountRepository.findByChargeId(chargeId))
                .allSatisfy(va -> assertThat(va.getStatus()).isEqualTo(VirtualAccountStatus.PAID));
        assertThat(paymentRepository.findByChargeIdWithVa(chargeId)).singleElement()
                .satisfies(p -> assertThat(p.getStatus()).isEqualTo(PaymentStatus.ACCEPTED));
    }

    // ------------------------------------------------------- finding 3: a payment is not undone

    @Test
    void cancelArrivingDuringAPayment_isRefused_andThePaymentStands() throws Exception {
        String chargeId = createCharge();

        Throwable cancel = whileUncommitted(
                () -> paymentService.apply(escrow, vaNumber, AMOUNT, "CHARGERACE-CANCEL-" + n, Instant.now()),
                () -> chargeService.cancel(consumer, chargeId));

        assertPaidInFull(chargeId);
        assertThat(cancel).isInstanceOf(InvalidRequestException.class);
        assertThat(webhookDeliveryRepository.findByChargeIdOrderByCreatedAtAsc(chargeId))
                .noneMatch(d -> d.getEventType() == WebhookEventType.CHARGE_CANCELLED);
    }

    @Test
    void repriceArrivingDuringAPayment_isRefused_andThePaymentStands() throws Exception {
        String chargeId = createCharge();

        Throwable reprice = whileUncommitted(
                () -> paymentService.apply(escrow, vaNumber, AMOUNT, "CHARGERACE-REPRICE-" + n, Instant.now()),
                () -> chargeService.reprice(consumer, chargeId, new BigDecimal("900000")));

        assertPaidInFull(chargeId);
        assertThat(reprice).isInstanceOf(InvalidRequestException.class);
        assertThat(reload(chargeId).getAmount()).isEqualByComparingTo(AMOUNT);
    }

    @Test
    void deadlineChangeArrivingDuringAPayment_isRefused_andThePaymentStands() throws Exception {
        String chargeId = createCharge();

        Throwable extend = whileUncommitted(
                () -> paymentService.apply(escrow, vaNumber, AMOUNT, "CHARGERACE-EXTEND-" + n, Instant.now()),
                () -> chargeService.extendExpiry(consumer, chargeId, Instant.now().plusSeconds(86400)));

        assertPaidInFull(chargeId);
        assertThat(extend).isInstanceOf(InvalidRequestException.class);
    }

    @Test
    void theSameReversalDeliveredTwice_reversesOnce() throws Exception {
        String chargeId = createCharge();
        String reference = "CHARGERACE-REVERSE-" + n;
        Instant paidAt = Instant.now();
        paymentService.apply(escrow, vaNumber, AMOUNT, reference, paidAt);

        Throwable second = whileUncommitted(
                () -> paymentService.reverse(escrow, vaNumber, reference, AMOUNT, paidAt.plusSeconds(60)),
                () -> paymentService.reverse(escrow, vaNumber, reference, AMOUNT, paidAt.plusSeconds(60)));

        assertThat(second).isNull();
        Charge charge = reload(chargeId);
        assertThat(charge.getStatus()).isEqualTo(ChargeStatus.ACTIVE);
        assertThat(charge.getCumulativePaid()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(webhookDeliveryRepository.findByChargeIdOrderByCreatedAtAsc(chargeId))
                .filteredOn(d -> d.getEventType() == WebhookEventType.PAYMENT_REVERSED)
                .hasSize(1);
    }

    // ---------------------------- finding 10: a reversal after the number has been issued again

    /**
     * A paid bill's number is free, and the consumer's next bill for the same payer takes it at
     * once. A reversal of the first payment then cannot have the number back — and that must not
     * stop the reversal: refused, it was refused again on every retry, and the consumer went on
     * believing the first bill was paid.
     */
    @Test
    void aReversalAfterTheNumberWasReissued_isApplied_andLeavesTheNumberWithItsNewHolder() {
        String first = createCharge();
        String reference = "CHARGERACE-REISSUED-" + n;
        Instant paidAt = Instant.now();
        paymentService.apply(escrow, vaNumber, AMOUNT, reference, paidAt);
        String next = chargeService.create(consumer, request("chargerace-next-" + n, null)).response().id();

        paymentService.reverse(escrow, vaNumber, reference, AMOUNT, paidAt.plusSeconds(60));

        Charge reversed = reload(first);
        assertThat(reversed.getStatus()).isEqualTo(ChargeStatus.ACTIVE);
        assertThat(reversed.getCumulativePaid()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(paymentRepository.findByChargeIdWithVa(first)).singleElement()
                .satisfies(p -> assertThat(p.getStatus()).isEqualTo(PaymentStatus.REVERSED));
        assertThat(webhookDeliveryRepository.findByChargeIdOrderByCreatedAtAsc(first))
                .filteredOn(d -> d.getEventType() == WebhookEventType.PAYMENT_REVERSED).hasSize(1);
        assertThat(virtualAccountRepository.findByChargeId(next))
                .allSatisfy(va -> assertThat(va.getStatus()).isEqualTo(VirtualAccountStatus.ACTIVE));
        assertThat(virtualAccountRepository.findByChargeId(first))
                .noneMatch(va -> va.getStatus() == VirtualAccountStatus.ACTIVE);
    }

    // ----------------------------------------- finding 11: the sweep and a deadline that moved

    @Test
    void aChargeWhoseDeadlineMovedAfterTheSweepSelectedIt_keepsItsVa() {
        // What the sweep holds when it reaches this charge: an id it selected while the deadline
        // was in the past. The consumer has since moved the deadline forward.
        String chargeId = chargeService.create(consumer,
                request("chargerace-ref-" + n, Instant.now().plusSeconds(86400))).response().id();

        reaper.expireOne(chargeId);

        assertThat(virtualAccountRepository.findByChargeId(chargeId))
                .allSatisfy(va -> assertThat(va.getStatus()).isEqualTo(VirtualAccountStatus.ACTIVE));
    }

    // ------------------------------------- finding 24: two creations at once, answered in kind

    private List<Object> together(Callable<?> a, Callable<?> b) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CyclicBarrier barrier = new CyclicBarrier(2);
            List<Future<Object>> futures = new ArrayList<>();
            for (Callable<?> call : List.of(a, b)) {
                futures.add(pool.submit(() -> {
                    barrier.await(30, TimeUnit.SECONDS);
                    try {
                        return call.call();
                    } catch (Exception e) {
                        return e;
                    }
                }));
            }
            List<Object> results = new ArrayList<>();
            for (Future<Object> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void theSameChargeCreatedTwiceAtOnce_isCreatedOnce_andBothCallersGetIt() throws Exception {
        // The race is a matter of timing, so it is run repeatedly: one clean pass proves little.
        for (int round = 0; round < 25; round++) {
            String payer = String.format("%03d%03d", n % 1000, round);
            CreateChargeRequest same = new CreateChargeRequest("chargerace-same-" + n + "-" + round, "Student",
                    null, null, ChargeType.CLOSED, AMOUNT, null,
                    List.of(new ChargeAccountRequest(escrow.getCode())), null, null, payer, "1");

            List<Object> results = together(
                    () -> chargeService.create(consumer, same),
                    () -> chargeService.create(consumer, same));

            assertThat(results).as("round %d", round)
                    .allSatisfy(r -> assertThat(r).isInstanceOf(ChargeService.CreateChargeOutcome.class));
            List<ChargeService.CreateChargeOutcome> outcomes = results.stream()
                    .map(ChargeService.CreateChargeOutcome.class::cast).toList();
            assertThat(outcomes).filteredOn(ChargeService.CreateChargeOutcome::created).hasSize(1);
            assertThat(outcomes.get(0).response().id()).isEqualTo(outcomes.get(1).response().id());
        }
    }

    @Test
    void twoChargesForOneNumberAtOnce_oneIsToldTheNumberIsBusy() throws Exception {
        for (int round = 0; round < 25; round++) {
            String payer = String.format("%03d%03d", n % 1000, round);
            String firstReference = "chargerace-busy-a-" + n + "-" + round;
            String secondReference = "chargerace-busy-b-" + n + "-" + round;

            List<Object> results = together(
                    () -> chargeService.create(consumer, new CreateChargeRequest(firstReference, "Student",
                            null, null, ChargeType.CLOSED, AMOUNT, null,
                            List.of(new ChargeAccountRequest(escrow.getCode())), null, null, payer, "2")),
                    () -> chargeService.create(consumer, new CreateChargeRequest(secondReference, "Student",
                            null, null, ChargeType.CLOSED, AMOUNT, null,
                            List.of(new ChargeAccountRequest(escrow.getCode())), null, null, payer, "2")));

            assertThat(results).as("round %d", round)
                    .filteredOn(r -> r instanceof ChargeService.CreateChargeOutcome).hasSize(1);
            assertThat(results).as("round %d", round)
                    .filteredOn(r -> r instanceof Exception).singleElement()
                    .isInstanceOfSatisfying(VaNumberBusyException.class, busy ->
                            assertThat(busy.getHeldByConsumerReference()).isIn(firstReference, secondReference));
        }
    }
}
