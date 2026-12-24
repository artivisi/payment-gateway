package com.artivisi.paymentgateway.service;

import com.artivisi.paymentgateway.AbstractIntegrationTest;
import com.artivisi.paymentgateway.adapter.spi.SettlementSource;
import com.artivisi.paymentgateway.dto.ChargeAccountRequest;
import com.artivisi.paymentgateway.dto.ConsumerRequest;
import com.artivisi.paymentgateway.dto.CreateChargeRequest;
import com.artivisi.paymentgateway.dto.EscrowAccountRequest;
import com.artivisi.paymentgateway.dto.SettlementAmountBasis;
import com.artivisi.paymentgateway.dto.SettlementCredit;
import com.artivisi.paymentgateway.entity.AuthScheme;
import com.artivisi.paymentgateway.entity.ChargeType;
import com.artivisi.paymentgateway.entity.Consumer;
import com.artivisi.paymentgateway.entity.ConsumerStatus;
import com.artivisi.paymentgateway.entity.DiscrepancyType;
import com.artivisi.paymentgateway.entity.EscrowAccount;
import com.artivisi.paymentgateway.entity.EscrowEnvironment;
import com.artivisi.paymentgateway.entity.HostingModel;
import com.artivisi.paymentgateway.entity.Operator;
import com.artivisi.paymentgateway.entity.PayerPadding;
import com.artivisi.paymentgateway.entity.ReconciliationRun;
import com.artivisi.paymentgateway.entity.ReconciliationSource;
import com.artivisi.paymentgateway.entity.ReconciliationStatus;
import com.artivisi.paymentgateway.entity.TransportProtocol;
import com.artivisi.paymentgateway.entity.VaAllocationStrategy;
import com.artivisi.paymentgateway.repository.EscrowAccountRepository;
import com.artivisi.paymentgateway.repository.OperatorRepository;
import com.artivisi.paymentgateway.repository.PaymentRepository;
import com.artivisi.paymentgateway.repository.ReconciliationDiscrepancyRepository;
import com.artivisi.paymentgateway.repository.ReconciliationRunRepository;
import com.artivisi.paymentgateway.repository.RoleRepository;
import com.artivisi.paymentgateway.web.pages.LoginPage;
import com.artivisi.paymentgateway.web.pages.admin.ReconciliationPage;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import dev.samstevens.totp.code.DefaultCodeGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SettlementPullIntegrationTest extends AbstractIntegrationTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    /** A bank whose list, and whose outages, the test decides. Serves only the escrow under test. */
    static class StubSource implements SettlementSource {
        final Map<LocalDate, List<SettlementCredit>> credits = new HashMap<>();
        final List<LocalDate> asked = new ArrayList<>();
        String escrowCode;
        LocalDate down;
        LocalDate silent;

        @Override public String provider() { return "demo"; }
        @Override public SettlementAmountBasis amountBasis() { return SettlementAmountBasis.GROSS; }

        @Override public List<SettlementCredit> fetch(EscrowAccount escrow, LocalDate period) {
            if (!escrow.getCode().equals(escrowCode)) {
                return List.of();
            }
            asked.add(period);
            if (period.equals(down)) {
                throw new IllegalStateException("bank refused the login");
            }
            if (period.equals(silent)) {
                // A portal that accepts the connection and never answers.
                try {
                    Thread.sleep(60_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted while the bank said nothing", e);
                }
            }
            return credits.getOrDefault(period, List.of());
        }
    }

    @TestConfiguration
    static class Config {
        @Bean StubSource stubSource() { return new StubSource(); }
    }

    @Autowired StubSource source;
    @Autowired SettlementPullService pullService;
    @Autowired EscrowAccountService escrowService;
    @Autowired ConsumerService consumerService;
    @Autowired ChargeService chargeService;
    @Autowired PaymentApplicationService paymentService;
    @Autowired EscrowAccountRepository escrowRepository;
    @Autowired PaymentRepository paymentRepository;
    @Autowired ReconciliationRunRepository runs;
    @Autowired ReconciliationDiscrepancyRepository discrepancies;
    @Autowired DashboardMetricsService dashboard;
    @Autowired OperatorRepository operatorRepository;
    @Autowired RoleRepository roleRepository;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired TotpService totpService;

    private final LocalDate today = LocalDate.now(ReconciliationService.SETTLEMENT_ZONE);
    private final LocalDate yesterday = today.minusDays(1);
    private EscrowAccount escrow;
    private Consumer consumer;

    @BeforeEach
    void seed() {
        int n = SEQ.incrementAndGet();
        escrow = escrowService.create(new EscrowAccountRequest("pull-demo-" + n, "demo",
                HostingModel.SELF_HOSTED, TransportProtocol.REST_JSON, AuthScheme.PROPRIETARY,
                EscrowEnvironment.SANDBOX, null, null, null, null, null, null, null, null,
                "930900111", "Operator Settlement", "93099", "940", 10, null, null, new BigDecimal("2000"),
                VaAllocationStrategy.PAYER_ENCODED, 1, PayerPadding.RIGHT, "", Map.of()));
        consumer = consumerService.create(new ConsumerRequest("pull-consumer-" + n, "Academic",
                "pull-client-" + n, "secret-" + n, "https://hook.example/" + n, ConsumerStatus.ACTIVE));
        source.credits.clear();
        source.asked.clear();
        source.down = null;
        source.silent = null;
        source.escrowCode = escrow.getCode();
    }

    /** One database serves every test class: an escrow left enabled would be swept by later ones. */
    @AfterEach
    void disable() {
        EscrowAccount stored = escrowRepository.findById(escrow.getId()).orElseThrow();
        stored.setEnabled(false);
        escrowRepository.save(stored);
    }

    private static Instant noon(LocalDate day) {
        return day.atTime(12, 0).atZone(ReconciliationService.SETTLEMENT_ZONE).toInstant();
    }

    private void charge(String va) {
        chargeService.create(consumer, new CreateChargeRequest("pull-ref-" + escrow.getCode() + va, "Student",
                null, null, ChargeType.CLOSED, new BigDecimal("100000"), null,
                List.of(new ChargeAccountRequest(escrow.getCode())), null, null,
                payerKeyOf("940", va), slotKeyOf("940", va)));
    }

    @Test
    void pullComparesGrossAmountsByJournalNumber_andNeverCreatesAPayment() {
        charge("9400000001");
        charge("9400000002");
        paymentService.apply(escrow, "9400000001", new BigDecimal("100000"), "TX1", noon(yesterday), "JRN1");
        source.credits.put(yesterday, List.of(
                new SettlementCredit("9400000001", "JRN1", new BigDecimal("100000"), noon(yesterday)),
                new SettlementCredit("9400000002", "JRN2", new BigDecimal("100000"), noon(yesterday))));
        long paymentsBefore = paymentRepository.count();

        ReconciliationRun run = pullService.pull(escrow, yesterday);

        assertThat(run.getStatus()).isEqualTo(ReconciliationStatus.COMPLETED);
        assertThat(run.getSource()).isEqualTo(ReconciliationSource.PULL);
        assertThat(run.getMatchedCount()).isEqualTo(1);
        assertThat(run.getRecoveredCount()).isZero();
        assertThat(discrepancies.findByReconciliationRunIdOrderByCreatedAtAsc(run.getId()))
                .extracting("type").containsExactly(DiscrepancyType.PAID_NOT_NOTIFIED_REPORTED);
        assertThat(paymentRepository.count()).isEqualTo(paymentsBefore);
    }

    @Test
    void aFailedFetchIsAFailedRunWithItsReason_notACleanOne() {
        long failedBefore = runs.countUnresolvedFailedPulls(Instant.EPOCH);
        source.down = yesterday;

        ReconciliationRun run = pullService.pull(escrow, yesterday);

        ReconciliationRun stored = runs.findById(run.getId()).orElseThrow();
        assertThat(stored.getStatus()).isEqualTo(ReconciliationStatus.FAILED);
        assertThat(stored.getError()).isEqualTo("bank refused the login");
        assertThat(stored.getMatchedCount()).isNull();
        assertThat(runs.countUnresolvedFailedPulls(Instant.EPOCH)).isEqualTo(failedBefore + 1);
        assertThat(dashboard.needsAttention(Instant.now()))
                .anyMatch(item -> item.toString().contains("could not be fetched from the bank"));

        source.down = null;
        pullService.pull(escrow, yesterday);
        assertThat(runs.countUnresolvedFailedPulls(Instant.EPOCH)).isEqualTo(failedBefore);
    }

    @Test
    void theScheduleStopsAtAFailure_andTheNextNightFillsTheGap() {
        LocalDate first = today.minusDays(7);
        LocalDate broken = today.minusDays(5);
        source.down = broken;

        pullService.pullOutstanding(today);
        assertThat(source.asked).containsExactly(first, first.plusDays(1), broken);

        source.asked.clear();
        source.down = null;
        pullService.pullOutstanding(today);
        assertThat(source.asked).containsExactly(broken, today.minusDays(4), today.minusDays(3),
                today.minusDays(2), yesterday);

        source.asked.clear();
        pullService.pullOutstanding(today);
        assertThat(source.asked).isEmpty();
    }

    /**
     * A bank that never answers must cost one pull, not the schedule. Waited on without limit, the
     * fetch held its thread for good: no later night was pulled, and on a single scheduler thread
     * webhook delivery and the expiry sweep stopped with it.
     */
    @Test
    void aBankThatNeverAnswers_isAFailedPullAfterTheTimeout() {
        source.silent = yesterday;
        long started = System.nanoTime();

        ReconciliationRun run = pullService.pull(escrow, yesterday);

        assertThat(java.time.Duration.ofNanos(System.nanoTime() - started)).isLessThan(java.time.Duration.ofSeconds(30));
        assertThat(run.getStatus()).isEqualTo(ReconciliationStatus.FAILED);
        assertThat(run.getError()).contains("did not answer");
    }

    /** Three jobs are scheduled; one of them waits on a bank. They must not share one thread. */
    @Test
    void scheduledJobsDoNotShareASingleThread(@Autowired org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler scheduler) {
        assertThat(scheduler.getScheduledThreadPoolExecutor().getCorePoolSize()).isGreaterThan(1);
    }

    @Test
    void anOperatorCanPullADayAndSeesWhyItFailed() throws Exception {
        Operator operator = new Operator();
        operator.setUsername("pull-operator");
        operator.setPasswordHash(passwordEncoder.encode("pull-operator-pass-1"));
        operator.setFullName("Pull Operator");
        operator.setRole(roleRepository.findByName("ADMIN").orElseThrow());
        operator.setEnabled(true);
        operator.setMfaEnabled(true);
        operator.setMfaSecret(totpService.generateSecret());
        operator.setMustChangePassword(false);
        operator.setFailedAttempts(0);
        operatorRepository.save(operator);

        try (Playwright playwright = Playwright.create(); Browser browser = playwright.chromium().launch()) {
            Page page = browser.newPage();
            String base = "http://localhost:" + port;
            LoginPage.open(page, base).login("pull-operator", "pull-operator-pass-1")
                    .verify(new DefaultCodeGenerator().generate(operator.getMfaSecret(),
                            Math.floorDiv(Instant.now().getEpochSecond(), 30)));

            ReconciliationPage list = ReconciliationPage.open(page, base).pull(escrow.getCode(), yesterday.toString());
            assertThat(list.root().textContent()).contains("Pulled " + escrow.getCode());

            source.down = yesterday;
            list.pull(escrow.getCode(), yesterday.toString());
            assertThat(list.root().textContent()).contains("bank refused the login").contains("FAILED");

            ReconciliationRun failed = runs.findAll().stream()
                    .filter(r -> r.getStatus() == ReconciliationStatus.FAILED
                            && r.getEscrowAccount().getId().equals(escrow.getId())).findFirst().orElseThrow();
            page.navigate(base + "/admin/reconciliations/" + failed.getId());
            assertThat(page.getByTestId("run-error").textContent()).contains("bank refused the login");
            assertThat(page.getByTestId("reconciliation-detail").textContent()).doesNotContain("clean run");
        }
    }

    @Test
    void aDayThatIsNotOverIsRefused() {
        assertThatThrownBy(() -> pullService.pull(escrow, today)).hasMessageContaining("is not over yet");
        assertThat(source.asked).isEmpty();
    }
}
