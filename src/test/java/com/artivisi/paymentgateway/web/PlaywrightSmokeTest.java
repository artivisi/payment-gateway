package com.artivisi.paymentgateway.web;

import com.artivisi.paymentgateway.AbstractIntegrationTest;
import com.artivisi.paymentgateway.CsvFixtures;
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
import com.artivisi.paymentgateway.entity.Operator;
import com.artivisi.paymentgateway.entity.TransportProtocol;
import com.artivisi.paymentgateway.entity.VaAllocationStrategy;
import com.artivisi.paymentgateway.repository.OperatorRepository;
import com.artivisi.paymentgateway.repository.RoleRepository;
import com.artivisi.paymentgateway.service.ChargeService;
import com.artivisi.paymentgateway.service.ConsumerService;
import com.artivisi.paymentgateway.service.EscrowAccountService;
import com.artivisi.paymentgateway.service.PaymentApplicationService;
import com.artivisi.paymentgateway.service.TotpService;
import com.artivisi.paymentgateway.web.pages.LoginPage;
import com.artivisi.paymentgateway.web.pages.admin.AuditListPage;
import com.artivisi.paymentgateway.web.pages.admin.BankIpListPage;
import com.artivisi.paymentgateway.web.pages.admin.ChargeDetailPage;
import com.artivisi.paymentgateway.web.pages.admin.ChargeListPage;
import com.artivisi.paymentgateway.web.pages.admin.ConsumerEditPage;
import com.artivisi.paymentgateway.web.pages.admin.ConsumerFormPage;
import com.artivisi.paymentgateway.web.pages.admin.ConsumerListPage;
import com.artivisi.paymentgateway.web.pages.admin.DashboardPage;
import com.artivisi.paymentgateway.web.pages.admin.EscrowEditPage;
import com.artivisi.paymentgateway.web.pages.admin.EscrowListPage;
import com.artivisi.paymentgateway.web.pages.admin.OperatorEditPage;
import com.artivisi.paymentgateway.web.pages.admin.OperatorListPage;
import com.artivisi.paymentgateway.web.pages.admin.PaymentDetailPage;
import com.artivisi.paymentgateway.web.pages.admin.PaymentListPage;
import com.artivisi.paymentgateway.web.pages.admin.ReconciliationPage;
import com.artivisi.paymentgateway.web.pages.admin.RoleListPage;
import com.artivisi.paymentgateway.web.pages.admin.WebhookListPage;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.options.FilePayload;
import dev.samstevens.totp.code.DefaultCodeGenerator;
import dev.samstevens.totp.exceptions.CodeGenerationException;
import dev.samstevens.totp.time.SystemTimeProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class PlaywrightSmokeTest extends AbstractIntegrationTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final String OPERATOR_USER = "pw-admin";
    private static final String OPERATOR_PASS = "playwright-pass-123456";

    @Autowired OperatorRepository operatorRepository;
    @Autowired RoleRepository roleRepository;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired TotpService totpService;
    @Autowired EscrowAccountService escrowAccountService;
    @Autowired ConsumerService consumerService;
    @Autowired ChargeService chargeService;
    @Autowired PaymentApplicationService paymentApplicationService;
    @Autowired com.artivisi.paymentgateway.service.ReconciliationService reconciliationService;
    @Autowired com.artivisi.paymentgateway.service.AnalysisReportService analysisReportService;

    private String operatorSecret;

    @BeforeEach
    void seedOperator() {
        Operator op = operatorRepository.findByUsername(OPERATOR_USER).orElseGet(() -> {
            Operator o = new Operator();
            o.setUsername(OPERATOR_USER);
            o.setPasswordHash(passwordEncoder.encode(OPERATOR_PASS));
            o.setFullName("Playwright Admin");
            o.setRole(roleRepository.findByName("ADMIN").orElseThrow());
            o.setEnabled(true);
            o.setMfaEnabled(true);
            o.setMfaSecret(totpService.generateSecret());
            o.setMustChangePassword(false);
            o.setFailedAttempts(0);
            return operatorRepository.save(o);
        });
        // A TOTP code is accepted once, and these tests log the same operator in several times
        // inside one thirty-second step. Each test starts as a fresh thirty seconds would.
        op.setMfaLastTimeStep(null);
        operatorRepository.save(op);
        this.operatorSecret = op.getMfaSecret();
    }

    private String base() {
        return "http://localhost:" + port;
    }

    private DashboardPage login(Page page) {
        return LoginPage.open(page, base())
                .login(OPERATOR_USER, OPERATOR_PASS)
                .verify(currentTotp());
    }

    private String currentTotp() {
        try {
            long counter = Math.floorDiv(new SystemTimeProvider().getTime(), 30);
            return new DefaultCodeGenerator().generate(operatorSecret, counter);
        } catch (CodeGenerationException e) {
            throw new IllegalStateException(e);
        }
    }

    private EscrowAccountRequest escrowRequest(String code) {
        return new EscrowAccountRequest(
                code, "demo", HostingModel.SELF_HOSTED, TransportProtocol.REST_JSON,
                AuthScheme.PROPRIETARY, EscrowEnvironment.SANDBOX, null, null, null, null, null, null, null, null,
                "900900111", "Settle", "90099", "900", 10, null, null, null,
                VaAllocationStrategy.PAYER_ENCODED, 1, PayerPadding.RIGHT, "", java.util.Map.of());
    }

    @Test
    void unauthenticatedAdminRedirectsToLogin() {
        try (Playwright playwright = Playwright.create()) {
            Browser browser = playwright.chromium().launch();
            Page page = browser.newPage();
            page.navigate(base() + "/admin");
            LoginPage loginPage = new LoginPage(page, base());
            assertThat(page.url()).contains("/login");
            assertThat(loginPage.root().count()).isEqualTo(1);
            browser.close();
        }
    }

    @Test
    void dashboardRenders() {
        try (Playwright playwright = Playwright.create()) {
            Browser browser = playwright.chromium().launch();
            Page page = browser.newPage();
            DashboardPage dashboard = login(page);
            page.navigate(base() + "/");   // redirects to /admin
            assertThat(page.url()).endsWith("/admin");
            assertThat(page.title()).isEqualTo("Dashboard · Payment Gateway");
            assertThat(dashboard.root().textContent()).contains("Escrow accounts").contains("Consumers");
            assertThat(dashboard.logo().count()).isEqualTo(1);
            browser.close();
        }
    }

    @Test
    void browseSectionsRender() {
        try (Playwright playwright = Playwright.create()) {
            Browser browser = playwright.chromium().launch();
            Page page = browser.newPage();
            // The browser reports a script or style the Content-Security-Policy refused as a console
            // error, and nothing else on these pages should produce one.
            java.util.List<String> consoleErrors = new java.util.ArrayList<>();
            page.onConsoleMessage(m -> { if ("error".equals(m.type())) consoleErrors.add(m.text()); });
            page.onPageError(consoleErrors::add);
            login(page);
            assertThat(EscrowListPage.open(page, base()).root().count()).as("escrow-list").isEqualTo(1);
            assertThat(ChargeListPage.open(page, base()).root().count()).as("charge-list").isEqualTo(1);
            assertThat(PaymentListPage.open(page, base()).root().count()).as("payment-list").isEqualTo(1);
            assertThat(ReconciliationPage.open(page, base()).root().count()).as("reconciliation-list").isEqualTo(1);
            assertThat(WebhookListPage.open(page, base()).root().count()).as("webhook-list").isEqualTo(1);
            assertThat(OperatorListPage.open(page, base()).root().count()).as("operator-list").isEqualTo(1);
            assertThat(RoleListPage.open(page, base()).root().count()).as("role-list").isEqualTo(1);
            assertThat(BankIpListPage.open(page, base()).root().count()).as("bank-ip-rule-list").isEqualTo(1);
            assertThat(AuditListPage.open(page, base()).root().count()).as("audit-list").isEqualTo(1);
            assertThat(page.evaluate("typeof htmx")).as("htmx loaded under the policy").isEqualTo("object");
            assertThat(consoleErrors).as("console errors, including refused scripts and styles").isEmpty();
            browser.close();
        }
    }

    @Test
    void escrowEditPageRenders() {
        EscrowAccount escrow = escrowAccountService.create(escrowRequest("pw-escrow-" + SEQ.incrementAndGet()));
        try (Playwright playwright = Playwright.create()) {
            Browser browser = playwright.chromium().launch();
            Page page = browser.newPage();
            login(page);
            EscrowEditPage editPage = EscrowEditPage.open(page, base(), escrow.getId());
            assertThat(editPage.root().count()).isEqualTo(1);
            // unlocked (no VAs) → structural selects rendered (verifies the SpEL T()/list expressions)
            assertThat(editPage.providerSelect().count()).isEqualTo(1);
            browser.close();
        }
    }

    @Test
    void createConsumerThroughUi() {
        int n = SEQ.incrementAndGet();
        String code = "ui-consumer-" + n;
        try (Playwright playwright = Playwright.create()) {
            Browser browser = playwright.chromium().launch();
            Page page = browser.newPage();
            login(page);
            ConsumerListPage list = ConsumerFormPage.open(page, base())
                    .fillCode(code)
                    .fillName("UI Test")
                    .fillClientId("ui-client-" + n)
                    .fillClientSecret("ui-secret")
                    .fillWebhookUrl("https://hook.example/ui")
                    .selectStatus("ACTIVE")
                    .submit();
            assertThat(list.root().textContent()).contains(code);
            browser.close();
        }
    }

    @Test
    void editConsumerThroughUi() {
        int n = SEQ.incrementAndGet();
        Consumer consumer = consumerService.create(new ConsumerRequest(
                "pw-edit-consumer-" + n, "Original Name", "pw-edit-client-" + n,
                "pw-secret", "https://hook.example/" + n, ConsumerStatus.ACTIVE));
        try (Playwright playwright = Playwright.create()) {
            Browser browser = playwright.chromium().launch();
            Page page = browser.newPage();
            login(page);
            ConsumerListPage list = ConsumerEditPage.open(page, base(), consumer.getId())
                    .fillName("Updated Name " + n)
                    .submit();
            assertThat(list.root().textContent()).contains("Updated Name " + n);
            browser.close();
        }
    }

    @Test
    void editOperatorThroughUi() {
        int n = SEQ.incrementAndGet();
        Operator op = new Operator();
        op.setUsername("pw-edit-op-" + n);
        op.setPasswordHash(passwordEncoder.encode("temp-pass-0001"));
        op.setFullName("Original Full Name " + n);
        op.setRole(roleRepository.findByName("OPERATOR").orElseThrow());
        op.setEnabled(true);
        op.setMfaEnabled(false);
        op.setMustChangePassword(false);
        op.setFailedAttempts(0);
        Operator saved = operatorRepository.save(op);

        try (Playwright playwright = Playwright.create()) {
            Browser browser = playwright.chromium().launch();
            Page page = browser.newPage();
            login(page);
            OperatorListPage list = OperatorEditPage.open(page, base(), saved.getId())
                    .fillFullName("Updated Full Name " + n)
                    .submit();
            assertThat(list.root().textContent()).contains("Updated Full Name " + n);
            browser.close();
        }
    }

    @Test
    void chargeDetailPageRenders() {
        int n = SEQ.incrementAndGet();
        String vaNumber = "900" + String.format("%07d", n);
        EscrowAccount escrow = escrowAccountService.create(escrowRequest("pw-chr-escrow-" + n));
        Consumer consumer = consumerService.create(new ConsumerRequest(
                "pw-chr-consumer-" + n, "Detail Consumer", "pw-chr-client-" + n,
                "pw-secret", "https://hook.example/" + n, ConsumerStatus.ACTIVE));
        String chargeId = chargeService.create(consumer, new CreateChargeRequest(
                "CHR-REF-" + n, "Test Payer", null, null,
                ChargeType.CLOSED, new BigDecimal("500000"), null,
                List.of(new ChargeAccountRequest(escrow.getCode())), null, null,
                payerKeyOf("900", vaNumber), slotKeyOf("900", vaNumber))).response().id();

        try (Playwright playwright = Playwright.create()) {
            Browser browser = playwright.chromium().launch();
            Page page = browser.newPage();
            login(page);
            ChargeDetailPage detailPage = ChargeDetailPage.open(page, base(), chargeId);
            assertThat(detailPage.root().count()).isEqualTo(1);
            assertThat(detailPage.root().textContent())
                    .contains("CHR-REF-" + n)
                    .contains("CLOSED")
                    .contains(vaNumber);
            browser.close();
        }
    }

    @Test
    void paymentDetailPageRenders() {
        int n = SEQ.incrementAndGet();
        String vaNumber = "900" + String.format("%07d", n);
        EscrowAccount escrow = escrowAccountService.create(escrowRequest("pw-pay-escrow-" + n));
        Consumer consumer = consumerService.create(new ConsumerRequest(
                "pw-pay-consumer-" + n, "Pay Consumer", "pw-pay-client-" + n,
                "pw-secret", "https://hook.example/" + n, ConsumerStatus.ACTIVE));
        chargeService.create(consumer, new CreateChargeRequest(
                "PAY-REF-" + n, "Payer", null, null,
                ChargeType.OPEN, new BigDecimal("500000"), null,
                List.of(new ChargeAccountRequest(escrow.getCode())), null, null,
                payerKeyOf("900", vaNumber), slotKeyOf("900", vaNumber)));
        String bankRef = "BANK-" + n;
        String paymentId = paymentApplicationService.apply(
                escrow, vaNumber, new BigDecimal("100000"), bankRef, Instant.now()).payment().getId();

        try (Playwright playwright = Playwright.create()) {
            Browser browser = playwright.chromium().launch();
            Page page = browser.newPage();
            login(page);
            PaymentDetailPage detailPage = PaymentDetailPage.open(page, base(), paymentId);
            assertThat(detailPage.root().count()).isEqualTo(1);
            assertThat(detailPage.root().textContent())
                    .contains(bankRef)
                    .contains(vaNumber)
                    .contains("PAY-REF-" + n);
            browser.close();
        }
    }

    @Test
    void reconciliationAdminImportShowsFlash() {
        int n = SEQ.incrementAndGet();
        // Escrow matching the settlement-sample.csv VA number space (prefix=940, length=10)
        escrowAccountService.create(new EscrowAccountRequest(
                "pw-recon-" + n, "demo", HostingModel.SELF_HOSTED, TransportProtocol.REST_JSON,
                AuthScheme.PROPRIETARY, EscrowEnvironment.SANDBOX, null, null, null, null, null, null, null, null,
                "940090111", "Settle", "90001", "940", 10, null, null,
                // This stub bank keeps nothing, stated explicitly: reconciliation refuses to run
                // against an escrow whose fee is unknown rather than compare gross against net.
                java.math.BigDecimal.ZERO,
                VaAllocationStrategy.PAYER_ENCODED, 1, PayerPadding.RIGHT, "", java.util.Map.of()));

        try (Playwright playwright = Playwright.create()) {
            Browser browser = playwright.chromium().launch();
            Page page = browser.newPage();
            login(page);
            ReconciliationPage recon = ReconciliationPage.open(page, base())
                    .selectEscrow("pw-recon-" + n)
                    .fillPeriod("2026-06-25")
                    .uploadSettlement(new FilePayload("settlement.csv", "text/csv",
                            CsvFixtures.bytes("/testdata/reconciliation/settlement-sample.csv")))
                    // The form has no default: a statement's amounts are net of the bank's fee, a
                    // transaction list's are gross, and the importer cannot tell them apart.
                    .selectAmountBasis("NET_OF_FEE")
                    .submit();
            assertThat(recon.root().textContent()).contains("Reconciliation completed:");
            browser.close();
        }
    }

    @Test
    void settlementClaimShowsWhatTheBankIsBeingAskedToConfirm() {
        int n = SEQ.incrementAndGet();
        var escrow = escrowAccountService.create(new EscrowAccountRequest(
                "pw-claim-" + n, "demo", HostingModel.SELF_HOSTED, TransportProtocol.REST_JSON,
                AuthScheme.PROPRIETARY, EscrowEnvironment.SANDBOX, null, null, null, null, null, null, null, null,
                "9990001234", "Settlement Account", "90001", "941", 10,
                null, null, new java.math.BigDecimal("2000"),
                VaAllocationStrategy.PAYER_ENCODED, 1, PayerPadding.RIGHT, "", java.util.Map.of()));
        var consumer = consumerService.create(new ConsumerRequest(
                "pw-claim-c-" + n, "Academic", "pw-claim-cid-" + n, "secret-" + n,
                "https://hook.example/" + n, ConsumerStatus.ACTIVE));

        // A payment we recorded that the settlement does not contain: the case finance has to put to
        // the bank: money it told us about that never reached the settlement account.
        String vaNumber = "9410000" + String.format("%03d", n % 1000);
        chargeService.create(consumer, new CreateChargeRequest(
                "pw-claim-ref-" + n, "Student", null, null, ChargeType.CLOSED,
                new java.math.BigDecimal("500000"), null,
                java.util.List.of(new ChargeAccountRequest(escrow.getCode())), null, null,
                payerKeyOf("941", vaNumber), slotKeyOf("941", vaNumber)));
        paymentApplicationService.apply(escrow, vaNumber, new java.math.BigDecimal("500000"),
                "CLAIM-REF-" + n, java.time.Instant.parse("2026-06-25T03:00:00Z"));

        var run = reconciliationService.reconcile(escrow, java.time.LocalDate.parse("2026-06-25"),
                java.util.List.of());

        try (Playwright playwright = Playwright.create()) {
            Browser browser = playwright.chromium().launch();
            Page page = browser.newPage();
            login(page);
            // Narrower than Playwright's 1280 default on purpose: the summary table fits at 1280 and
            // overflows at 1100, so a check at the default viewport sees nothing wrong. 1100 is an
            // ordinary laptop content width and close to what the print stylesheet lays out to.
            page.setViewportSize(1100, 1400);
            page.navigate(base() + "/admin/reconciliations/" + run.getId() + "/claim");
            String claim = page.getByTestId("settlement-claim").textContent();

            // Addressed to the bank: which account and period, what is being claimed, and in words
            // the recipient can act on rather than an enum name.
            assertThat(claim)
                    .contains("9990001234")
                    .contains("2026-06-25")
                    .contains("NOTIFIED_NOT_SETTLED")
                    .contains("no matching credit appears in the settlement")
                    .contains("500000");

            // NOTE: this asserts the text is present, NOT that it is legible. On 2026-08-25 the
            // summary table overflowed its card at this width — the explanation cut off mid-sentence
            // and the Count and Amount columns never reached the screen — and a textContent check
            // passed throughout. Attempts to catch it from bounding boxes and from
            // scrollWidth/clientWidth both failed to fire, so the layout is currently guarded by
            // nothing but a person looking at it. Needs a visual-diff check, not another assertion.
            browser.close();
        }
    }

    @Test
    void discrepancyReviewListsWhatTheBankHasNotSettled() {
        int n = SEQ.incrementAndGet();
        var escrow = escrowAccountService.create(new EscrowAccountRequest(
                "pw-disc-" + n, "demo", HostingModel.SELF_HOSTED, TransportProtocol.REST_JSON,
                AuthScheme.PROPRIETARY, EscrowEnvironment.SANDBOX, null, null, null, null, null, null, null, null,
                "9990001234", "Settlement Account", "90001", "942", 10,
                null, null, new java.math.BigDecimal("2000"),
                VaAllocationStrategy.PAYER_ENCODED, 1, PayerPadding.RIGHT, "", java.util.Map.of()));
        var consumer = consumerService.create(new ConsumerRequest(
                "pw-disc-c-" + n, "Academic", "pw-disc-cid-" + n, "secret-" + n,
                "https://hook.example/" + n, ConsumerStatus.ACTIVE));
        String vaNumber = "9420000" + String.format("%03d", n % 1000);
        chargeService.create(consumer, new CreateChargeRequest(
                "pw-disc-ref-" + n, "Student", null, null, ChargeType.CLOSED,
                new java.math.BigDecimal("750000"), null,
                java.util.List.of(new ChargeAccountRequest(escrow.getCode())), null, null,
                payerKeyOf("942", vaNumber), slotKeyOf("942", vaNumber)));
        paymentApplicationService.apply(escrow, vaNumber, new java.math.BigDecimal("750000"),
                "DISC-REF-" + n, java.time.Instant.parse("2026-06-26T03:00:00Z"));
        reconciliationService.reconcile(escrow, java.time.LocalDate.parse("2026-06-26"),
                java.util.List.of(), false,
                com.artivisi.paymentgateway.dto.SettlementAmountBasis.NET_OF_FEE);

        try (Playwright playwright = Playwright.create()) {
            Browser browser = playwright.chromium().launch();
            Page page = browser.newPage();
            login(page);
            page.navigate(base() + "/admin/reconciliations/discrepancies?type=NOTIFIED_NOT_SETTLED");
            String review = page.getByTestId("discrepancy-review").textContent();

            // The row has to carry the period and account it belongs to: a discrepancy with no
            // context is not something finance can put to the bank.
            assertThat(review)
                    .contains("2026-06-26")
                    .contains("pw-disc-" + n)
                    .contains("NOTIFIED_NOT_SETTLED")
                    .contains(vaNumber)
                    .contains("750000");
            browser.close();
        }
    }

    @Test
    void auditLogNamesChargesByBillNumberAndVaRatherThanUuid() {
        int n = SEQ.incrementAndGet();
        var escrow = escrowAccountService.create(new EscrowAccountRequest(
                "pw-audit-" + n, "demo", HostingModel.SELF_HOSTED, TransportProtocol.REST_JSON,
                AuthScheme.PROPRIETARY, EscrowEnvironment.SANDBOX, null, null, null, null, null, null, null, null,
                "9990001234", "Settlement Account", "90001", "943", 10,
                null, null, new java.math.BigDecimal("2000"),
                VaAllocationStrategy.PAYER_ENCODED, 1, PayerPadding.RIGHT, "", java.util.Map.of()));
        var consumer = consumerService.create(new ConsumerRequest(
                "pw-audit-c-" + n, "Academic", "pw-audit-cid-" + n, "secret-" + n,
                "https://hook.example/" + n, ConsumerStatus.ACTIVE));
        String vaNumber = "9430000" + String.format("%03d", n % 1000);
        String billNumber = "20260825" + String.format("%08d", n % 100000000);
        // consumerReference is an opaque id, exactly as account-receivable sends it — the bill number
        // is the only thing on this charge finance would recognise.
        // Unique per run, so searching it proves the lookup rather than matching every other fixture.
        String payerName = "Payer " + n;
        var created = chargeService.create(consumer, new CreateChargeRequest(
                java.util.UUID.randomUUID().toString(), payerName, null, null,
                ChargeType.CLOSED, new java.math.BigDecimal("250000"), null,
                java.util.List.of(new ChargeAccountRequest(escrow.getCode())),
                "Daftar ulang", billNumber,
                payerKeyOf("943", vaNumber), slotKeyOf("943", vaNumber)));

        try (Playwright playwright = Playwright.create()) {
            Browser browser = playwright.chromium().launch();
            Page page = browser.newPage();
            login(page);
            // Searched the way finance arrives: holding the bill number off a bank statement, not a
            // charge id. The log stores the id, so this only works because the search resolves the
            // charge behind the event.
            page.navigate(base() + "/admin/audit?q=" + billNumber);
            String log = page.getByTestId("audit-list").textContent();

            assertThat(log)
                    .as("the row must be addressed by what finance can trace")
                    .contains(billNumber)
                    .contains(vaNumber)
                    .contains(payerName);

            // The VA number is the other thing they hold — it is what the student typed and what the
            // settlement line carries.
            page.navigate(base() + "/admin/audit?q=" + vaNumber);
            assertThat(page.getByTestId("audit-list").textContent())
                    .as("a VA number must find the charge it belongs to")
                    .contains(billNumber);

            // A payer name, for when neither number is to hand.
            page.navigate(base() + "/admin/audit?q=" + payerName.replace(" ", "%20"));
            assertThat(page.getByTestId("audit-list").textContent())
                    .as("a payer name must find their charge")
                    .contains(billNumber);
            browser.close();
        }
    }

    // --- Behaviour attached by static/js/admin.js. The Content-Security-Policy refuses inline
    // script, so each of these works only if the shared script loaded and found its data- hook.

    @Test
    void onlyOneNavigationGroupIsOpen_andAnOutsideClickClosesIt() {
        try (Playwright playwright = Playwright.create()) {
            Browser browser = playwright.chromium().launch();
            Page page = browser.newPage();
            login(page);
            String openGroups = "Array.from(document.querySelectorAll('details.nav-group[open]'))"
                    + ".map(d => d.querySelector('summary').textContent.trim()).join(',')";

            page.locator("details.nav-group > summary", new Page.LocatorOptions().setHasText("Operations")).click();
            assertThat(page.evaluate(openGroups)).isEqualTo("Operations");

            page.locator("details.nav-group > summary", new Page.LocatorOptions().setHasText("Setup")).click();
            assertThat(page.evaluate(openGroups)).as("opening one closes the other").isEqualTo("Setup");

            page.locator("main").first().click(new com.microsoft.playwright.Locator.ClickOptions().setPosition(5, 5));
            assertThat(page.evaluate(openGroups)).as("a click outside closes it").isEqualTo("");
            browser.close();
        }
    }

    @Test
    void theCopyButtonPutsTheFullChargeReferenceOnTheClipboard() {
        int n = SEQ.incrementAndGet();
        String vaNumber = "900" + String.format("%07d", n);
        EscrowAccount escrow = escrowAccountService.create(escrowRequest("pw-copy-escrow-" + n));
        Consumer consumer = consumerService.create(new ConsumerRequest(
                "pw-copy-consumer-" + n, "Copy Consumer", "pw-copy-client-" + n,
                "pw-secret", "https://hook.example/" + n, ConsumerStatus.ACTIVE));
        String chargeId = chargeService.create(consumer, new CreateChargeRequest(
                "COPY-REF-" + n, "Test Payer", null, null,
                ChargeType.CLOSED, new BigDecimal("500000"), null,
                List.of(new ChargeAccountRequest(escrow.getCode())), null, null,
                payerKeyOf("900", vaNumber), slotKeyOf("900", vaNumber))).response().id();

        try (Playwright playwright = Playwright.create()) {
            Browser browser = playwright.chromium().launch();
            Page page = browser.newContext(new Browser.NewContextOptions()
                    .setPermissions(List.of("clipboard-read", "clipboard-write"))).newPage();
            login(page);
            page.navigate(base() + "/admin/charges?q=COPY-REF-" + n);
            page.locator("[data-copy='" + chargeId + "']").click();
            assertThat(page.evaluate("navigator.clipboard.readText()")).isEqualTo(chargeId);
            browser.close();
        }
    }

    @Test
    void thePrintButtonOnASettlementClaimPrints() {
        int n = SEQ.incrementAndGet();
        var escrow = escrowAccountService.create(new EscrowAccountRequest(
                "pw-print-" + n, "demo", HostingModel.SELF_HOSTED, TransportProtocol.REST_JSON,
                AuthScheme.PROPRIETARY, EscrowEnvironment.SANDBOX, null, null, null, null, null, null, null, null,
                "900900222", "Settlement Account", "90002", "942", 10,
                null, null, new BigDecimal("0"),
                VaAllocationStrategy.PAYER_ENCODED, 1, PayerPadding.RIGHT, "", java.util.Map.of()));
        var run = reconciliationService.reconcile(escrow, java.time.LocalDate.parse("2026-06-25"),
                java.util.List.of());

        try (Playwright playwright = Playwright.create()) {
            Browser browser = playwright.chromium().launch();
            Page page = browser.newPage();
            // Stands in for the print dialog, which a headless browser does not have.
            page.addInitScript("window.print = () => { window.__printed = true; }");
            login(page);
            page.navigate(base() + "/admin/reconciliations/" + run.getId() + "/claim");
            page.getByTestId("print-claim").click();
            assertThat(page.evaluate("window.__printed === true")).isEqualTo(true);
            browser.close();
        }
    }

    @Test
    void choosingAnEarlierAnalysisRunOpensIt() {
        var older = analysisReportService.store(analysisReport("Earlier run", "2026-05-01T00:00:00Z"));
        analysisReportService.store(analysisReport("Later run", "2026-06-01T00:00:00Z"));

        try (Playwright playwright = Playwright.create()) {
            Browser browser = playwright.chromium().launch();
            Page page = browser.newPage();
            login(page);
            page.navigate(base() + "/admin/analysis");
            page.selectOption("#run", older.getId());
            page.waitForURL("**/admin/analysis/" + older.getId());
            assertThat(page.locator("body").textContent()).contains("Earlier run");
            browser.close();
        }
    }

    private static com.artivisi.paymentgateway.dto.AnalysisReportRequest analysisReport(String title, String generatedAt) {
        return new com.artivisi.paymentgateway.dto.AnalysisReportRequest(
                "collection-aging", title, "browser test", null, java.time.Instant.parse(generatedAt),
                List.of(new com.artivisi.paymentgateway.dto.AnalysisReportRequest.Cohort(
                        "all", "All bills", 10, 6, 12, new BigDecimal("1000000"), new BigDecimal("600000"))),
                null, null);
    }

    /** The one place the admin UI asks htmx for a fragment: an adapter's settings, by provider. */
    @Test
    void choosingAProviderSwapsInThatAdaptersSettings() {
        try (Playwright playwright = Playwright.create()) {
            Browser browser = playwright.chromium().launch();
            Page page = browser.newPage();
            java.util.List<String> consoleErrors = new java.util.ArrayList<>();
            page.onConsoleMessage(m -> { if ("error".equals(m.type())) consoleErrors.add(m.text()); });
            page.onPageError(consoleErrors::add);
            login(page);
            page.navigate(base() + "/admin/escrow-accounts/new");

            page.selectOption("#provider", "demo-snap");
            page.waitForSelector("#adapter-settings [name='setting.snap.partnerId']");
            page.selectOption("#provider", "demo");
            page.waitForSelector("#adapter-settings:has-text('reads no settings')");

            assertThat(page.locator("#adapter-settings").count()).as("swapped in place, not nested").isEqualTo(1);
            assertThat(page.evaluate("htmx.config.noSwap.includes('4xx') && htmx.config.noSwap.includes('5xx')"))
                    .as("error responses are not swapped into the page").isEqualTo(true);
            assertThat(consoleErrors).as("console errors").isEmpty();
            browser.close();
        }
    }
}
