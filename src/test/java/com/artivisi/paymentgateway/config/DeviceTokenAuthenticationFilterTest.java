package com.artivisi.paymentgateway.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A device token is an operator's, and only the management API takes one. Bank callbacks and the
 * consumer API also arrive with a bearer header (a SNAP access token), and checking each of those
 * against every device token — one bcrypt comparison apiece — put that cost on the payment path.
 */
class DeviceTokenAuthenticationFilterTest {

    private final DeviceTokenAuthenticationFilter filter = new DeviceTokenAuthenticationFilter(null);

    private boolean examines(String path) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", path);
        request.setServletPath(path);
        return !filter.shouldNotFilter(request);
    }

    @Test
    void theManagementApiIsExamined() {
        assertThat(examines("/api/escrow-accounts")).isTrue();
        assertThat(examines("/api/escrow-accounts/some-escrow/reconciliations")).isTrue();
        assertThat(examines("/api/consumers/some-consumer")).isTrue();
        assertThat(examines("/api/analysis-reports")).isTrue();
    }

    @Test
    void bankCallbacksAndTheConsumerApiAreNot() {
        assertThat(examines("/api/bank/demo")).isFalse();
        assertThat(examines("/api/bank/demo-snap/v1.0/transfer-va/payment")).isFalse();
        assertThat(examines("/api/charges")).isFalse();
        assertThat(examines("/api/device/token")).isFalse();
    }

    @Test
    void aPathThatOnlyStartsWithAManagementPrefixIsNot() {
        assertThat(examines("/api/consumers-export")).isFalse();
    }
}
