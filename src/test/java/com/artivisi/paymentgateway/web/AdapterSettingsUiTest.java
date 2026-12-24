package com.artivisi.paymentgateway.web;

import com.artivisi.paymentgateway.AbstractIntegrationTest;
import com.artivisi.paymentgateway.adapter.AdapterSettingsIntegrationTest;
import com.artivisi.paymentgateway.dto.EscrowAccountRequest;
import com.artivisi.paymentgateway.entity.AuthScheme;
import com.artivisi.paymentgateway.entity.EscrowAccount;
import com.artivisi.paymentgateway.entity.EscrowEnvironment;
import com.artivisi.paymentgateway.entity.HostingModel;
import com.artivisi.paymentgateway.entity.Operator;
import com.artivisi.paymentgateway.entity.PayerPadding;
import com.artivisi.paymentgateway.entity.TransportProtocol;
import com.artivisi.paymentgateway.entity.VaAllocationStrategy;
import com.artivisi.paymentgateway.repository.EscrowAccountRepository;
import com.artivisi.paymentgateway.repository.OperatorRepository;
import com.artivisi.paymentgateway.repository.RoleRepository;
import com.artivisi.paymentgateway.service.EscrowAccountService;
import com.artivisi.paymentgateway.service.TotpService;
import com.artivisi.paymentgateway.web.pages.LoginPage;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import dev.samstevens.totp.code.DefaultCodeGenerator;
import dev.samstevens.totp.exceptions.CodeGenerationException;
import dev.samstevens.totp.time.SystemTimeProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The admin escrow forms render the fields an adapter declares, swap them when the provider changes,
 * never show a secret, and keep a secret left blank.
 */
@Import(AdapterSettingsIntegrationTest.SettingsBank.class)
class AdapterSettingsUiTest extends AbstractIntegrationTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final String USER = "pw-settings";
    private static final String PASS = "playwright-settings-123456";
    private static final String TOKEN = "ui-secret-token";

    @Autowired OperatorRepository operatorRepository;
    @Autowired RoleRepository roleRepository;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired TotpService totpService;
    @Autowired EscrowAccountService escrowService;
    @Autowired EscrowAccountRepository escrowRepository;

    private String mfaSecret;

    @BeforeEach
    void seedOperator() {
        Operator op = operatorRepository.findByUsername(USER).orElseGet(() -> {
            Operator o = new Operator();
            o.setUsername(USER);
            o.setPasswordHash(passwordEncoder.encode(PASS));
            o.setFullName("Settings UI");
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
        mfaSecret = op.getMfaSecret();
    }

    @AfterEach
    void disableWhatThisTestCreated() {
        escrowRepository.findByProvider("settings-bank").forEach(e -> {
            e.setEnabled(false);
            escrowRepository.save(e);
        });
    }

    private String base() {
        return "http://localhost:" + port;
    }

    private void login(Page page) {
        try {
            long counter = Math.floorDiv(new SystemTimeProvider().getTime(), 30);
            LoginPage.open(page, base()).login(USER, PASS)
                    .verify(new DefaultCodeGenerator().generate(mfaSecret, counter));
        } catch (CodeGenerationException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void choosingAProviderSwapsInItsDeclaredFields() {
        try (Playwright playwright = Playwright.create()) {
            Browser browser = playwright.chromium().launch();
            Page page = browser.newPage();
            login(page);
            page.navigate(base() + "/admin/escrow-accounts/new");
            assertThat(page.locator("[name='setting.bank.partnerId']").count()).isZero();

            page.selectOption("#provider", "settings-bank");
            page.locator("[name='setting.bank.partnerId']").waitFor();

            assertThat(page.locator("select[name='setting.bank.signature'] option:checked").textContent())
                    .as("an enum starts unselected: no default value").isEqualTo("—");
            assertThat(page.locator("input[name='setting.bank.token']").getAttribute("type")).isEqualTo("password");
            browser.close();
        }
    }

    @Test
    void theEditFormShowsValuesButNotSecrets_andABlankSecretIsKept() {
        int n = SEQ.incrementAndGet();
        EscrowAccount escrow = escrowService.create(new EscrowAccountRequest(
                "settings-ui-" + n, "settings-bank", HostingModel.SELF_HOSTED, TransportProtocol.REST_JSON,
                AuthScheme.PROPRIETARY, EscrowEnvironment.SANDBOX, null, null, null, null, null, null, null, null,
                "950900111", "Operator Settlement", "95099", "950", 10, null, null, null,
                VaAllocationStrategy.PAYER_ENCODED, 1, PayerPadding.LEFT, "",
                Map.of("bank.partnerId", "P-01", "bank.signature", "rsa", "bank.token", TOKEN)));

        try (Playwright playwright = Playwright.create()) {
            Browser browser = playwright.chromium().launch();
            Page page = browser.newPage();
            login(page);
            page.navigate(base() + "/admin/escrow-accounts/" + escrow.getId() + "/edit");

            assertThat(page.inputValue("[name='setting.bank.partnerId']")).isEqualTo("P-01");
            assertThat(page.inputValue("[name='setting.bank.signature']")).isEqualTo("rsa");
            assertThat(page.inputValue("[name='setting.bank.token']")).isEmpty();
            assertThat(page.content()).doesNotContain(TOKEN).contains("Set; leave blank to keep it.");

            page.fill("[name='setting.bank.partnerId']", "P-09");
            page.click("button:has-text('Save changes')");
            page.waitForURL(url -> url.endsWith("/admin/escrow-accounts"));
            browser.close();
        }

        EscrowAccount saved = escrowService.get(escrow.getId());
        assertThat(saved.setting("bank.partnerId")).isEqualTo("P-09");
        assertThat(saved.setting("bank.token")).isEqualTo(TOKEN);
    }
}
