package com.artivisi.paymentgateway.adapter.snap;

import com.artivisi.paymentgateway.entity.EscrowAccount;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;

/**
 * Authenticates a SNAP transaction before any business logic runs: bearer token, signature in the
 * escrow's declared mode, {@code X-TIMESTAMP} within the escrow's window, and the escrow's partner
 * and channel ids. Every failure is a {@link SnapRefusal}; nothing here touches a charge.
 */
@Component
public class SnapGuard {

    private final SnapTokenService tokenService;

    public SnapGuard(SnapTokenService tokenService) {
        this.tokenService = tokenService;
    }

    /** The headers a SNAP transaction carries, as received. */
    public record Headers(String authorization, String timestamp, String signature,
                          String partnerId, String externalId, String channelId) {
    }

    @SnapSpec({"snap.sec.transaction.signature.symmetric", "snap.sec.transaction.signature.asymmetric",
            "snap.sec.transaction.headers"})
    public EscrowAccount authenticate(String provider, Headers headers, String method, String path, String rawBody) {
        String accessToken = bearer(headers.authorization());
        EscrowAccount escrow = tokenService.resolve(provider, accessToken)
                .orElseThrow(() -> new SnapRefusal(401, "01", "Invalid Token (B2B)"));
        require(headers.timestamp(), "X-TIMESTAMP");
        require(headers.externalId(), "X-EXTERNAL-ID");
        require(headers.partnerId(), "X-PARTNER-ID");
        require(headers.channelId(), "CHANNEL-ID");

        boolean valid = SnapSettings.asymmetric(escrow)
                ? SnapSignatures.verifyAsymmetric(escrow.getPublicKey(), method, path, rawBody,
                        headers.timestamp(), headers.signature())
                : SnapSignatures.verifySymmetric(escrow.getClientSecret(), method, path, accessToken, rawBody,
                        headers.timestamp(), headers.signature());
        if (!valid) {
            throw new SnapRefusal(401, "00", "Unauthorized. Signature");
        }
        requireWithinWindow(escrow, headers.timestamp());
        if (!escrow.setting(SnapSettings.PARTNER_ID).equals(headers.partnerId())) {
            throw new SnapRefusal(401, "00", "Unauthorized. X-PARTNER-ID");
        }
        if (!escrow.setting(SnapSettings.CHANNEL_ID).equals(headers.channelId())) {
            throw new SnapRefusal(401, "00", "Unauthorized. CHANNEL-ID");
        }
        return escrow;
    }

    /**
     * {@code yyyy-MM-ddTHH:mm:ss[.SSS]TZD}. The offset is required: a timestamp without one could be
     * read in either the bank's zone or ours, and the two differ by hours.
     */
    @SnapSpec("snap.sec.timestamp-format")
    static void requireWithinWindow(EscrowAccount escrow, String timestamp) {
        if (timestamp == null) {
            throw new SnapRefusal(400, "02", "Invalid Mandatory Field X-TIMESTAMP");
        }
        Instant sent;
        try {
            sent = OffsetDateTime.parse(timestamp).toInstant();
        } catch (DateTimeParseException e) {
            throw new SnapRefusal(400, "01", "Invalid Field Format X-TIMESTAMP");
        }
        Duration window = SnapSettings.timestampWindow(escrow);
        if (Duration.between(sent, Instant.now()).abs().compareTo(window) > 0) {
            throw new SnapRefusal(401, "00", "Unauthorized. X-TIMESTAMP outside " + window);
        }
    }

    private static void require(String value, String header) {
        if (value == null || value.isBlank()) {
            throw new SnapRefusal(400, "02", "Invalid Mandatory Field " + header);
        }
    }

    private static String bearer(String authorization) {
        String prefix = "Bearer ";
        return authorization != null && authorization.startsWith(prefix)
                ? authorization.substring(prefix.length()) : null;
    }
}
