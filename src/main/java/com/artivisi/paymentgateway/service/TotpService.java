package com.artivisi.paymentgateway.service;

import com.artivisi.paymentgateway.config.AdminSecurityProperties;
import dev.samstevens.totp.code.CodeGenerator;
import dev.samstevens.totp.code.DefaultCodeGenerator;
import dev.samstevens.totp.code.HashingAlgorithm;
import dev.samstevens.totp.exceptions.CodeGenerationException;
import dev.samstevens.totp.exceptions.QrGenerationException;
import dev.samstevens.totp.qr.QrData;
import dev.samstevens.totp.qr.QrGenerator;
import dev.samstevens.totp.qr.ZxingPngQrGenerator;
import dev.samstevens.totp.secret.DefaultSecretGenerator;
import dev.samstevens.totp.secret.SecretGenerator;
import dev.samstevens.totp.time.SystemTimeProvider;
import dev.samstevens.totp.time.TimeProvider;
import dev.samstevens.totp.util.Utils;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.OptionalLong;

/** RFC 6238 TOTP for admin MFA: secret generation, enrolment QR, and code verification. */
@Service
public class TotpService {

    private final SecretGenerator secretGenerator = new DefaultSecretGenerator();
    private final QrGenerator qrGenerator = new ZxingPngQrGenerator();
    private static final int PERIOD_SECONDS = 30;
    /** Tolerate +/- one period of clock skew between the server and the authenticator. */
    private static final int ALLOWED_STEP_DISCREPANCY = 1;

    private final CodeGenerator codeGenerator = new DefaultCodeGenerator();
    private final TimeProvider timeProvider = new SystemTimeProvider();
    private final String issuer;

    public TotpService(AdminSecurityProperties properties) {
        this.issuer = properties.mfa().issuer();
    }

    public String generateSecret() {
        return secretGenerator.generate();
    }

    /** A {@code data:image/png;base64,...} URI of the enrolment QR for the authenticator app. */
    public String qrDataUri(String username, String secret) {
        QrData data = new QrData.Builder()
                .label(username)
                .secret(secret)
                .issuer(issuer)
                .algorithm(HashingAlgorithm.SHA1)
                .digits(6)
                .period(PERIOD_SECONDS)
                .build();
        try {
            return Utils.getDataUriForImage(qrGenerator.generate(data), qrGenerator.getImageMimeType());
        } catch (QrGenerationException e) {
            throw new IllegalStateException("failed to generate TOTP enrolment QR", e);
        }
    }

    public boolean verify(String secret, String code) {
        return matchingTimeStep(secret, code).isPresent();
    }

    /**
     * The RFC 6238 time step {@code code} is valid for, or empty when it is valid for none in the
     * accepted window.
     *
     * <p>The step is returned, and not just a yes, because the caller has to remember it: a code
     * stays valid for up to ninety seconds, and the only way to refuse its second use is to know
     * which step the first use spent.
     */
    public OptionalLong matchingTimeStep(String secret, String code) {
        if (secret == null || code == null || code.isBlank()) {
            return OptionalLong.empty();
        }
        byte[] presented = code.trim().getBytes(StandardCharsets.UTF_8);
        long current = Math.floorDiv(timeProvider.getTime(), PERIOD_SECONDS);
        OptionalLong matched = OptionalLong.empty();
        // Every step is computed and compared whatever the outcome of the others, so the time
        // taken does not say which step, if any, matched.
        for (long step = current - ALLOWED_STEP_DISCREPANCY; step <= current + ALLOWED_STEP_DISCREPANCY; step++) {
            byte[] expected;
            try {
                expected = codeGenerator.generate(secret, step).getBytes(StandardCharsets.UTF_8);
            } catch (CodeGenerationException e) {
                throw new IllegalStateException("failed to compute TOTP code", e);
            }
            if (MessageDigest.isEqual(expected, presented)) {
                matched = OptionalLong.of(step);
            }
        }
        return matched;
    }
}
