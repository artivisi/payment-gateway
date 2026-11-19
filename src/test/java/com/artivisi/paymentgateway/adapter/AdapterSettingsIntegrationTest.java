package com.artivisi.paymentgateway.adapter;

import com.artivisi.paymentgateway.AbstractIntegrationTest;
import com.artivisi.paymentgateway.adapter.spi.BankAdapter;
import com.artivisi.paymentgateway.adapter.spi.BankAdapterRegistry;
import com.artivisi.paymentgateway.adapter.spi.SettingSpec;
import com.artivisi.paymentgateway.adapter.spi.SettingType;
import com.artivisi.paymentgateway.dto.EscrowAccountRequest;
import com.artivisi.paymentgateway.dto.EscrowAccountResponse;
import com.artivisi.paymentgateway.dto.EscrowUpdateRequest;
import com.artivisi.paymentgateway.entity.AuthScheme;
import com.artivisi.paymentgateway.entity.EscrowAccount;
import com.artivisi.paymentgateway.entity.EscrowEnvironment;
import com.artivisi.paymentgateway.entity.HostingModel;
import com.artivisi.paymentgateway.entity.PayerPadding;
import com.artivisi.paymentgateway.entity.TransportProtocol;
import com.artivisi.paymentgateway.entity.VaAllocationStrategy;
import com.artivisi.paymentgateway.repository.EscrowAccountRepository;
import com.artivisi.paymentgateway.service.EscrowAccountService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Settings an adapter declares are checked against each escrow on create, update, enable and
 * startup, stored encrypted, and never returned.
 */
public class AdapterSettingsIntegrationTest extends AbstractIntegrationTest {

    private static final String PROVIDER = "settings-bank";
    private static final String TOKEN = "s3cret-token-value";
    private static final AtomicInteger SEQ = new AtomicInteger();

    /** Registered here, not shipped: the engine publishes one worked adapter, which needs no settings. */
    @TestConfiguration
    public static class SettingsBank {
        @Bean
        BankAdapter settingsBankAdapter() {
            return new BankAdapter() {
                @Override public String provider() { return PROVIDER; }
                @Override public HostingModel hostingModel() { return HostingModel.SELF_HOSTED; }
                @Override public String inboundPath() { return "/api/bank/settings-bank"; }
                @Override public List<SettingSpec> settings() {
                    return List.of(
                            new SettingSpec("bank.partnerId", SettingType.STRING, true, false, List.of(),
                                    "Partner id the bank assigned"),
                            new SettingSpec("bank.signature", SettingType.ENUM, true, false,
                                    List.of("hmac", "rsa"), "Signature method"),
                            new SettingSpec("bank.window", SettingType.DURATION, false, false, List.of(),
                                    "How old a request may be"),
                            new SettingSpec("bank.token", SettingType.STRING, true, true, List.of(),
                                    "Shared token"));
                }
            };
        }
    }

    @Autowired EscrowAccountService escrowService;
    @Autowired EscrowAccountRepository escrowRepository;
    @Autowired BankAdapterRegistry registry;
    @Autowired JdbcTemplate jdbc;

    /**
     * The database outlives this context. An enabled escrow left behind for a provider only this
     * context registers would stop every later context at the registry's startup check.
     */
    @AfterEach
    void disableWhatThisTestCreated() {
        escrowRepository.findByProvider(PROVIDER).forEach(e -> {
            e.setEnabled(false);
            escrowRepository.save(e);
        });
    }

    private static Map<String, String> complete() {
        Map<String, String> settings = new HashMap<>();
        settings.put("bank.partnerId", "P-01");
        settings.put("bank.signature", "hmac");
        settings.put("bank.token", TOKEN);
        return settings;
    }

    private static EscrowAccountRequest create(String code, Map<String, String> settings) {
        return new EscrowAccountRequest(code, PROVIDER, HostingModel.SELF_HOSTED, TransportProtocol.REST_JSON,
                AuthScheme.PROPRIETARY, EscrowEnvironment.SANDBOX, null, null, null, null, null, null, null, null,
                "940900111", "Operator Settlement", "94099", "940", 10, null, null, null,
                VaAllocationStrategy.PAYER_ENCODED, 1, PayerPadding.LEFT, "", settings);
    }

    private static EscrowUpdateRequest update(Map<String, String> settings) {
        return new EscrowUpdateRequest(PROVIDER, HostingModel.SELF_HOSTED, TransportProtocol.REST_JSON,
                AuthScheme.PROPRIETARY, EscrowEnvironment.SANDBOX, null, null, null, null, null, null, null, null,
                "940900111", "Operator Settlement", "94099", "940", 10, null, null, null,
                VaAllocationStrategy.PAYER_ENCODED, 1, PayerPadding.LEFT, "", settings);
    }

    private String code() {
        return "settings-" + SEQ.incrementAndGet();
    }

    @Test
    void createRefusesAMissingRequiredSettingByName() {
        Map<String, String> settings = complete();
        settings.remove("bank.signature");
        String code = code();
        assertThatThrownBy(() -> escrowService.create(create(code, settings)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(code)
                .hasMessageContaining("bank.signature is required");
    }

    @Test
    void createRefusesASettingTheAdapterDoesNotDeclare() {
        Map<String, String> settings = complete();
        settings.put("bank.typo", "x");
        assertThatThrownBy(() -> escrowService.create(create(code(), settings)))
                .hasMessageContaining("does not declare: [bank.typo]");
    }

    @Test
    void aMalformedValueIsRefusedWithoutEchoingIt() {
        Map<String, String> settings = complete();
        settings.put("bank.signature", "md5-please");
        settings.put("bank.window", "five minutes");
        assertThatThrownBy(() -> escrowService.create(create(code(), settings)))
                .hasMessageContaining("bank.signature must be one of [hmac, rsa]")
                .hasMessageNotContaining("md5-please");
    }

    @Test
    void createRefusesAProviderThisBuildCannotServe() {
        EscrowAccountRequest r = create(code(), Map.of());
        EscrowAccountRequest absent = new EscrowAccountRequest(r.code(), "no-such-bank", r.hostingModel(),
                r.transport(), r.authScheme(), r.activeEnvironment(), null, null, null, null, null, null, null, null,
                r.settlementAccountNumber(), r.settlementAccountName(), r.companyId(), r.vaPrefix(), r.vaDigitLength(),
                null, null, null, r.allocationStrategy(), r.slotDigits(), r.payerPadding(), r.interbankPrefix(), Map.of());
        assertThatThrownBy(() -> escrowService.create(absent))
                .hasMessageContaining("no adapter for provider 'no-such-bank'");
    }

    @Test
    void settingsAreStoredEncryptedAndReadBack() {
        EscrowAccount created = escrowService.create(create(code(), complete()));

        String raw = jdbc.queryForObject("select adapter_settings from escrow_account where id = ?",
                String.class, created.getId());
        assertThat(raw).doesNotContain(TOKEN).doesNotContain("P-01");
        EscrowAccount reloaded = escrowService.get(created.getId());
        assertThat(reloaded.setting("bank.token")).isEqualTo(TOKEN);
        assertThat(reloaded.setting("bank.partnerId")).isEqualTo("P-01");
        assertThatThrownBy(() -> reloaded.setting("bank.window"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no setting bank.window");
    }

    @Test
    void theApiReportsWhichSettingsAreSetButNeverTheirValues() {
        EscrowAccount created = escrowService.create(create(code(), complete()));
        EscrowAccountResponse response = EscrowAccountResponse.from(escrowService.get(created.getId()));
        assertThat(response.adapterSettingKeys()).containsExactly("bank.partnerId", "bank.signature", "bank.token");
        assertThat(response.toString()).doesNotContain(TOKEN);
    }

    @Test
    void aSecretLeftBlankOnUpdateKeepsItsValue_otherBlanksRemoveTheirs() {
        EscrowAccount created = escrowService.create(create(code(), complete()));
        Map<String, String> edited = complete();
        edited.put("bank.token", "");
        edited.put("bank.partnerId", "P-02");
        edited.put("bank.window", "PT5M");

        escrowService.update(created.getId(), update(edited));

        EscrowAccount reloaded = escrowService.get(created.getId());
        assertThat(reloaded.setting("bank.token")).isEqualTo(TOKEN);
        assertThat(reloaded.setting("bank.partnerId")).isEqualTo("P-02");
        assertThat(reloaded.setting("bank.window")).isEqualTo("PT5M");

        Map<String, String> cleared = complete();
        cleared.put("bank.partnerId", "");
        assertThatThrownBy(() -> escrowService.update(created.getId(), update(cleared)))
                .hasMessageContaining("bank.partnerId is required");
    }

    @Test
    void aDisabledEscrowMayBeIncompleteButCannotBeEnabledThatWay() {
        EscrowAccount created = escrowService.create(create(code(), complete()));
        escrowService.setEnabled(created.getId(), false);
        Map<String, String> partial = complete();
        partial.put("bank.signature", "");

        escrowService.update(created.getId(), update(partial));

        assertThatThrownBy(() -> escrowService.setEnabled(created.getId(), true))
                .hasMessageContaining("bank.signature is required");
    }

    @Test
    void startupRefusesEveryEnabledEscrowWithInvalidSettings_naming_each() {
        EscrowAccount first = escrowService.create(create(code(), complete()));
        EscrowAccount second = escrowService.create(create(code(), complete()));
        // Bypass the service, as a direct database edit or a bad migration would.
        for (EscrowAccount e : List.of(first, second)) {
            EscrowAccount stored = escrowRepository.findById(e.getId()).orElseThrow();
            Map<String, String> broken = new HashMap<>(stored.getAdapterSettings());
            broken.remove("bank.partnerId");
            stored.setAdapterSettings(broken);
            escrowRepository.save(stored);
        }

        assertThatThrownBy(registry::afterSingletonsInstantiated)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(first.getCode())
                .hasMessageContaining(second.getCode())
                .hasMessageContaining("bank.partnerId is required");
    }
}
