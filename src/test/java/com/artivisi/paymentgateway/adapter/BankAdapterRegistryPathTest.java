package com.artivisi.paymentgateway.adapter;

import com.artivisi.paymentgateway.adapter.spi.BankAdapter;
import com.artivisi.paymentgateway.adapter.spi.BankAdapterRegistry;
import com.artivisi.paymentgateway.adapter.spi.SettingSpec;
import com.artivisi.paymentgateway.entity.HostingModel;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Which adapter a request path belongs to. The IP allowlist is keyed by the answer, so a wrong one
 * is a bank checked against another bank's rules.
 */
class BankAdapterRegistryPathTest {

    private static BankAdapter adapter(String provider, String path) {
        return new BankAdapter() {
            @Override public String provider() { return provider; }
            @Override public HostingModel hostingModel() { return HostingModel.SELF_HOSTED; }
            @Override public String inboundPath() { return path; }
            @Override public List<SettingSpec> settings() { return List.of(); }
        };
    }

    private static BankAdapterRegistry registry(BankAdapter... adapters) {
        // The repository is only read by the startup checks, which a plain constructor call skips.
        return new BankAdapterRegistry(List.of(adapters), null);
    }

    private static String providerFor(BankAdapterRegistry registry, String path) {
        return registry.forPath(path).map(BankAdapter::provider).orElse(null);
    }

    @Test
    void aPathThatOnlyBeginsWithAnothersText_belongsToItsOwnAdapter() {
        BankAdapterRegistry registry = registry(adapter("x", "/api/bank/x"), adapter("x-snap", "/api/bank/x-snap"));

        assertThat(providerFor(registry, "/api/bank/x")).isEqualTo("x");
        assertThat(providerFor(registry, "/api/bank/x/payment")).isEqualTo("x");
        assertThat(providerFor(registry, "/api/bank/x-snap")).isEqualTo("x-snap");
        assertThat(providerFor(registry, "/api/bank/x-snap/v1.0/transfer-va/payment")).isEqualTo("x-snap");
    }

    @Test
    void aPathUnderTwoAdapters_belongsToTheMoreSpecificOne() {
        BankAdapterRegistry registry = registry(adapter("outer", "/ws/bank"), adapter("inner", "/ws/bank/inner"));

        assertThat(providerFor(registry, "/ws/bank/inner/notify")).isEqualTo("inner");
        assertThat(providerFor(registry, "/ws/bank/other")).isEqualTo("outer");
    }

    @Test
    void aPathNoAdapterServes_belongsToNone() {
        BankAdapterRegistry registry = registry(adapter("x", "/api/bank/x"));

        assertThat(registry.forPath("/api/bank/xy")).isEmpty();
        assertThat(registry.forPath("/api/bank")).isEmpty();
    }

    @Test
    void twoAdaptersAtOnePath_areRefused() {
        assertThatThrownBy(() -> registry(adapter("a", "/api/bank/shared"), adapter("b", "/api/bank/shared")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("/api/bank/shared");
    }
}
