package com.artivisi.paymentgateway.adapter.snap;

import com.artivisi.paymentgateway.adapter.spi.SettingSpec;
import com.artivisi.paymentgateway.adapter.spi.SettingType;
import com.artivisi.paymentgateway.entity.EscrowAccount;

import java.time.Duration;
import java.util.List;

/**
 * The escrow settings every SNAP adapter reads. A SNAP adapter's {@code settings()} includes
 * {@link #SPECS}, plus anything of its own. All required: none has a value that could be assumed.
 */
public final class SnapSettings {

    public static final String SIGNATURE = "snap.signature";
    public static final String PARTNER_ID = "snap.partnerId";
    public static final String CHANNEL_ID = "snap.channelId";
    public static final String TIMESTAMP_WINDOW = "snap.timestampWindow";

    public static final String HMAC_SHA512 = "hmac-sha512";
    public static final String RSA_SHA256 = "rsa-sha256";

    public static final List<SettingSpec> SPECS = List.of(
            new SettingSpec(SIGNATURE, SettingType.ENUM, true, false, List.of(HMAC_SHA512, RSA_SHA256),
                    "Transaction signature the bank uses: hmac-sha512 (symmetric, keyed by the client secret)"
                            + " or rsa-sha256 (asymmetric, verified with the escrow's public key)"),
            new SettingSpec(PARTNER_ID, SettingType.STRING, true, false, List.of(),
                    "X-PARTNER-ID the bank sends on every transaction"),
            new SettingSpec(CHANNEL_ID, SettingType.STRING, true, false, List.of(),
                    "CHANNEL-ID the bank sends on every transaction"),
            new SettingSpec(TIMESTAMP_WINDOW, SettingType.DURATION, true, false, List.of(),
                    "How far X-TIMESTAMP may differ from our clock, e.g. PT5M"));

    private SnapSettings() {
    }

    static boolean asymmetric(EscrowAccount escrow) {
        return RSA_SHA256.equals(escrow.setting(SIGNATURE));
    }

    static Duration timestampWindow(EscrowAccount escrow) {
        return Duration.parse(escrow.setting(TIMESTAMP_WINDOW));
    }
}
