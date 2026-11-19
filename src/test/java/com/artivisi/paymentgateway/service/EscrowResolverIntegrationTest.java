package com.artivisi.paymentgateway.service;

import com.artivisi.paymentgateway.AbstractIntegrationTest;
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
import com.artivisi.paymentgateway.exception.NotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Routing of an inbound bank message to its escrow by provider + number space. A wrong resolution
 * is a cross-escrow payment, so every branch fails loud: no match, ambiguous overlap, blank input.
 * Each test uses its own number prefix so escrows from other tests can't leak into the candidates;
 * they all belong to one provider this test registers, because an escrow is created enabled and must
 * name an adapter the build has.
 */
class EscrowResolverIntegrationTest extends AbstractIntegrationTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final String PROVIDER = "resolver-bank";

    @org.springframework.boot.test.context.TestConfiguration
    static class ResolverBank {
        @org.springframework.context.annotation.Bean
        com.artivisi.paymentgateway.adapter.spi.BankAdapter resolverBankAdapter() {
            return new com.artivisi.paymentgateway.adapter.spi.BankAdapter() {
                @Override public String provider() { return PROVIDER; }
                @Override public HostingModel hostingModel() { return HostingModel.SELF_HOSTED; }
                @Override public String inboundPath() { return "/api/bank/resolver-bank"; }
                @Override public List<com.artivisi.paymentgateway.adapter.spi.SettingSpec> settings() {
                    return List.of();
                }
            };
        }
    }

    @Autowired com.artivisi.paymentgateway.repository.EscrowAccountRepository escrowRepository;

    /** The database outlives this context; an enabled escrow for this test's provider would stop later ones. */
    @org.junit.jupiter.api.AfterEach
    void disableWhatThisTestCreated() {
        escrowRepository.findByProvider(PROVIDER).forEach(e -> {
            e.setEnabled(false);
            escrowRepository.save(e);
        });
    }

    @Autowired EscrowAccountService escrowService;
    @Autowired ConsumerService consumerService;
    @Autowired ChargeService chargeService;
    @Autowired EscrowResolver escrowResolver;

    private Consumer consumer;
    private final String provider = PROVIDER;
    /** Two digits unique to this test, after the shared 96; every prefix below is built from it. */
    private String space;

    private EscrowAccountRequest escrowRequest(String code, String prefix) {
        return new EscrowAccountRequest(code, provider, HostingModel.SELF_HOSTED, TransportProtocol.REST_JSON,
                AuthScheme.PROPRIETARY, EscrowEnvironment.SANDBOX, null, null, null, null, null, null, null, null,
                "960900111", "Operator Settlement", "96099", prefix, 10, null, null, null,
                VaAllocationStrategy.PAYER_ENCODED, 1, PayerPadding.RIGHT, "", java.util.Map.of());
    }

    @BeforeEach
    void seed() {
        int n = SEQ.incrementAndGet();
        space = "96" + String.format("%02d", n);
        consumer = consumerService.create(new ConsumerRequest(
                "rslv-consumer-" + n, "Academic", "rslv-client-" + n, "secret-" + n,
                "https://hook.example/" + n, ConsumerStatus.ACTIVE));
    }

    @Test
    void singleEscrowMatchingSpace_resolvesByPrefix() {
        EscrowAccount a = escrowService.create(escrowRequest("rslv-a-" + SEQ.get(), space + "1"));
        escrowService.create(escrowRequest("rslv-b-" + SEQ.get(), space + "2"));

        assertThat(escrowResolver.resolveForVaNumber(provider, space + "100001").getId())
                .isEqualTo(a.getId());
    }

    @Test
    void noEscrowMatchingSpace_failsLoud() {
        escrowService.create(escrowRequest("rslv-a-" + SEQ.get(), space + "1"));

        assertThatThrownBy(() -> escrowResolver.resolveForVaNumber(provider, "9999000001"))
                .isInstanceOf(NotFoundException.class)
                .hasMessageContaining("no " + provider + " escrow");
    }

    @Test
    void overlappingSpaces_disambiguatedByRegisteredVa() {
        escrowService.create(escrowRequest("rslv-a-" + SEQ.get(), space + "3"));
        EscrowAccount b = escrowService.create(escrowRequest("rslv-b-" + SEQ.get(), space + "3"));

        // The VA is registered in escrow B only.
        chargeService.create(consumer, new CreateChargeRequest(
                "rslv-ref-" + SEQ.get(), "Student", null, null, ChargeType.CLOSED, new BigDecimal("100000"), null,
                List.of(new ChargeAccountRequest(b.getCode())), null, null,
                payerKeyOf(space + "3", space + "300001"), slotKeyOf(space + "3", space + "300001")));

        assertThat(escrowResolver.resolveForVaNumber(provider, space + "300001").getId())
                .isEqualTo(b.getId());
    }

    @Test
    void overlappingSpaces_unregisteredVaIsAmbiguousAndFailsLoud() {
        escrowService.create(escrowRequest("rslv-a-" + SEQ.get(), space + "3"));
        escrowService.create(escrowRequest("rslv-b-" + SEQ.get(), space + "3"));

        assertThatThrownBy(() -> escrowResolver.resolveForVaNumber(provider, space + "399999"))
                .isInstanceOf(NotFoundException.class)
                .hasMessageContaining("ambiguous");
    }

    @Test
    void blankVaNumber_failsLoud() {
        assertThatThrownBy(() -> escrowResolver.resolveForVaNumber(provider, " "))
                .isInstanceOf(NotFoundException.class)
                .hasMessageContaining("required");
    }
}
