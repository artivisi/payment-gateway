package com.artivisi.paymentgateway.adapter.snap;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * SNAP 1.0.2 signatures. The access-token request is signed asymmetrically; a transaction is
 * signed with HMAC-SHA512 (symmetric, binds the access token) or SHA256withRSA (asymmetric, does
 * not). The signing helpers exist for tests and for a future outbound SNAP client.
 *
 * <p>Inbound verification hashes the body exactly as received: the caller minified it before
 * signing, and re-serialising it here could only produce a different hash. A signature arrives as
 * Base64 or as hex; the standard allows both, and the two are told apart by length, since a hex
 * signature is exactly twice the byte length while Base64 of the same bytes never is.
 */
public final class SnapSignatures {

    private static final Pattern HEX = Pattern.compile("[0-9A-Fa-f]+");
    private static final int HMAC_SHA512_BYTES = 64;

    private SnapSignatures() {
    }

    @SnapSpec("snap.sec.access-token.signature")
    public static String tokenStringToSign(String clientId, String timestamp) {
        return clientId + "|" + timestamp;
    }

    @SnapSpec("snap.sec.access-token.signature")
    public static String signToken(PrivateKey privateKey, String clientId, String timestamp) {
        return Base64.getEncoder().encodeToString(rsaSign(privateKey, tokenStringToSign(clientId, timestamp)));
    }

    @SnapSpec("snap.sec.access-token.signature")
    public static boolean verifyToken(String publicKeyPem, String clientId, String timestamp, String signature) {
        return rsaVerify(publicKeyPem, tokenStringToSign(clientId, timestamp), signature);
    }

    @SnapSpec({"snap.sec.transaction.signature.symmetric", "snap.sec.body-minify", "snap.sec.endpoint-url"})
    public static String symmetricStringToSign(String method, String path, String accessToken,
                                               String body, String timestamp) {
        return method + ":" + path + ":" + accessToken + ":" + sha256HexLower(body) + ":" + timestamp;
    }

    @SnapSpec({"snap.sec.transaction.signature.asymmetric", "snap.sec.body-minify", "snap.sec.endpoint-url"})
    public static String asymmetricStringToSign(String method, String path, String body, String timestamp) {
        return method + ":" + path + ":" + sha256HexLower(body) + ":" + timestamp;
    }

    @SnapSpec("snap.sec.transaction.signature.symmetric")
    public static String signSymmetric(String clientSecret, String method, String path, String accessToken,
                                       String body, String timestamp) {
        return Base64.getEncoder().encodeToString(
                hmac(clientSecret, symmetricStringToSign(method, path, accessToken, body, timestamp)));
    }

    @SnapSpec("snap.sec.transaction.signature.symmetric")
    public static boolean verifySymmetric(String clientSecret, String method, String path, String accessToken,
                                          String body, String timestamp, String signature) {
        if (signature == null || clientSecret == null) {
            return false;
        }
        byte[] presented = decode(signature, HMAC_SHA512_BYTES);
        byte[] expected = hmac(clientSecret, symmetricStringToSign(method, path, accessToken, body, timestamp));
        return presented != null && MessageDigest.isEqual(expected, presented);
    }

    @SnapSpec("snap.sec.transaction.signature.asymmetric")
    public static String signAsymmetric(PrivateKey privateKey, String method, String path, String body,
                                        String timestamp) {
        return Base64.getEncoder().encodeToString(
                rsaSign(privateKey, asymmetricStringToSign(method, path, body, timestamp)));
    }

    @SnapSpec("snap.sec.transaction.signature.asymmetric")
    public static boolean verifyAsymmetric(String publicKeyPem, String method, String path, String body,
                                           String timestamp, String signature) {
        return rsaVerify(publicKeyPem, asymmetricStringToSign(method, path, body, timestamp), signature);
    }

    @SnapSpec("snap.sec.body-minify")
    public static String sha256HexLower(String body) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((body == null ? "" : body).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static byte[] hmac(String secret, String stringToSign) {
        try {
            Mac mac = Mac.getInstance("HmacSHA512");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA512"));
            return mac.doFinal(stringToSign.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA512 unavailable", e);
        }
    }

    private static byte[] rsaSign(PrivateKey key, String stringToSign) {
        try {
            Signature s = Signature.getInstance("SHA256withRSA");
            s.initSign(key);
            s.update(stringToSign.getBytes(StandardCharsets.UTF_8));
            return s.sign();
        } catch (Exception e) {
            throw new IllegalStateException("SHA256withRSA signing failed", e);
        }
    }

    private static boolean rsaVerify(String publicKeyPem, String stringToSign, String signature) {
        if (signature == null || publicKeyPem == null) {
            return false;
        }
        RSAPublicKey key = (RSAPublicKey) parsePublicKey(publicKeyPem);
        byte[] presented = decode(signature, (key.getModulus().bitLength() + 7) / 8);
        if (presented == null) {
            return false;
        }
        try {
            Signature s = Signature.getInstance("SHA256withRSA");
            s.initVerify(key);
            s.update(stringToSign.getBytes(StandardCharsets.UTF_8));
            return s.verify(presented);
        } catch (Exception e) {
            return false;
        }
    }

    /** Hex when it is hex of exactly the expected length, otherwise Base64; null when neither decodes. */
    private static byte[] decode(String signature, int expectedBytes) {
        String s = signature.strip();
        if (s.length() == expectedBytes * 2 && HEX.matcher(s).matches()) {
            return HexFormat.of().parseHex(s.toLowerCase(java.util.Locale.ROOT));
        }
        try {
            return Base64.getDecoder().decode(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static PublicKey parsePublicKey(String pem) {
        String base64 = pem.replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replaceAll("\\s", "");
        try {
            return KeyFactory.getInstance("RSA").generatePublic(
                    new X509EncodedKeySpec(Base64.getDecoder().decode(base64)));
        } catch (Exception e) {
            throw new IllegalStateException("escrow public key is not an RSA X.509 key", e);
        }
    }
}
