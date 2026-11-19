package com.artivisi.paymentgateway.adapter.snap;

import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

class SnapSignaturesTest {

    private static final String TS = "2026-06-25T10:00:00+07:00";
    private static final String PATH = "/v1.0/transfer-va/inquiry";

    private static KeyPair rsaKeyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    @Test
    @SnapSpec("snap.sec.access-token.signature")
    void tokenSignatureRoundTrips() throws Exception {
        KeyPair keyPair = rsaKeyPair();
        String publicKeyPem = Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded());

        String signature = SnapSignatures.signToken(keyPair.getPrivate(), "client-a", TS);

        assertThat(SnapSignatures.verifyToken(publicKeyPem, "client-a", TS, signature)).isTrue();
        assertThat(SnapSignatures.verifyToken(publicKeyPem, "client-a", "2026-06-25T10:05:00+07:00", signature))
                .as("different timestamp must not verify").isFalse();
    }

    @Test
    @SnapSpec({"snap.sec.transaction.signature.symmetric", "snap.sec.endpoint-url"})
    void symmetricSignatureRoundTrips_inBase64AndInHex() {
        String body = "{\"virtualAccountNo\":\"  12345 9999999\"}";
        String base64 = SnapSignatures.signSymmetric("secret", "POST", PATH, "token-123", body, TS);
        String hex = HexFormat.of().formatHex(Base64.getDecoder().decode(base64)).toUpperCase(Locale.ROOT);

        assertThat(SnapSignatures.verifySymmetric("secret", "POST", PATH, "token-123", body, TS, base64)).isTrue();
        assertThat(SnapSignatures.verifySymmetric("secret", "POST", PATH, "token-123", body, TS, hex))
                .as("the standard allows uppercase hex").isTrue();
        assertThat(SnapSignatures.verifySymmetric("secret", "POST", PATH, "token-123", "{\"x\":1}", TS, base64))
                .as("tampered body must not verify").isFalse();
        assertThat(SnapSignatures.verifySymmetric("secret", "POST", PATH, "token-999", body, TS, base64))
                .as("the symmetric form binds the access token").isFalse();
    }

    @Test
    @SnapSpec("snap.sec.transaction.signature.asymmetric")
    void asymmetricSignatureRoundTrips_withoutTheAccessToken() throws Exception {
        KeyPair keyPair = rsaKeyPair();
        String publicKeyPem = Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded());
        String body = "{\"a\":1}";
        String signature = SnapSignatures.signAsymmetric(keyPair.getPrivate(), "POST", PATH, body, TS);
        String hex = HexFormat.of().formatHex(Base64.getDecoder().decode(signature)).toUpperCase(Locale.ROOT);

        assertThat(SnapSignatures.verifyAsymmetric(publicKeyPem, "POST", PATH, body, TS, signature)).isTrue();
        assertThat(SnapSignatures.verifyAsymmetric(publicKeyPem, "POST", PATH, body, TS, hex)).isTrue();
        assertThat(SnapSignatures.verifyAsymmetric(publicKeyPem, "POST", PATH, "{\"a\":2}", TS, signature)).isFalse();
    }

    @Test
    void garbageSignatureIsRejectedNotThrown() {
        assertThat(SnapSignatures.verifySymmetric("secret", "POST", PATH, "t", "{}", TS, "%%%not-a-signature")).isFalse();
    }

    @Test
    @SnapSpec("snap.sec.body-minify")
    void emptyBodyHashesEmptyString() {
        assertThat(SnapSignatures.sha256HexLower(""))
                .isEqualTo("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
    }
}
