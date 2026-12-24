package com.artivisi.paymentgateway.adapter.demosnap;

import com.artivisi.paymentgateway.AbstractIntegrationTest;
import com.artivisi.paymentgateway.adapter.snap.SnapExchange;
import com.artivisi.paymentgateway.adapter.snap.SnapRefusal;
import com.artivisi.paymentgateway.adapter.snap.SnapSettings;
import com.artivisi.paymentgateway.adapter.snap.SnapSignatures;
import com.artivisi.paymentgateway.adapter.snap.SnapSpec;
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
import com.artivisi.paymentgateway.repository.PaymentRepository;
import com.artivisi.paymentgateway.service.ChargeService;
import com.artivisi.paymentgateway.service.ConsumerService;
import com.artivisi.paymentgateway.service.EscrowAccountService;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

/**
 * The engine's SNAP layer end to end, through the invented SNAP bank: token, signatures in both
 * modes and both encodings, the timestamp window, partner and channel checks, and the
 * X-EXTERNAL-ID claim that commits with the work or not at all.
 */
class DemoSnapBankIntegrationTest extends AbstractIntegrationTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final String BASE = "/api/bank/demo-snap/v1.0";
    private static final String TOKEN = BASE + "/access-token/b2b";
    private static final String INQUIRY = BASE + "/transfer-va/inquiry";
    private static final String PAYMENT = BASE + "/transfer-va/payment";
    private static final String CHANNEL = "6011";
    private static final DateTimeFormatter SNAP_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX");

    @Autowired EscrowAccountService escrowService;
    @Autowired ConsumerService consumerService;
    @Autowired ChargeService chargeService;
    @Autowired PaymentRepository paymentRepository;
    @Autowired SnapExchange exchange;

    private KeyPair keys;
    private String clientId;
    private String secret;
    private String partnerId;
    private String vaNumber;
    private Consumer consumer;
    private int n;

    @BeforeEach
    void seed() throws Exception {
        n = SEQ.incrementAndGet();
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keys = generator.generateKeyPair();
        consumer = consumerService.create(new ConsumerRequest(
                "dsnap-consumer-" + n, "Academic", "dsnap-client-" + n, "secret-" + n,
                "https://hook.example/" + n, ConsumerStatus.ACTIVE));
        setUpEscrow("dsnap-" + n, SnapSettings.HMAC_SHA512, "970", "97");
    }

    /** Points this test at a fresh escrow and a CLOSED charge of Rp 1.000.000 on it. */
    private EscrowAccount setUpEscrow(String code, String signatureMode, String prefix, String companySuffix) {
        clientId = code + "-client";
        secret = code + "-secret";
        partnerId = "PARTNER-" + code;
        String publicKey = Base64.getEncoder().encodeToString(keys.getPublic().getEncoded());
        EscrowAccount escrow = escrowService.create(new EscrowAccountRequest(code, "demo-snap",
                HostingModel.SELF_HOSTED, TransportProtocol.REST_JSON, AuthScheme.SNAP, EscrowEnvironment.SANDBOX,
                clientId, secret, null, null, null, publicKey, null, null,
                "970900111", "Operator Settlement", companySuffix + "099", prefix, 10, null, null, null,
                VaAllocationStrategy.PAYER_ENCODED, 1, PayerPadding.LEFT, "",
                Map.of(SnapSettings.SIGNATURE, signatureMode, SnapSettings.PARTNER_ID, partnerId,
                        SnapSettings.CHANNEL_ID, CHANNEL, SnapSettings.TIMESTAMP_WINDOW, "PT5M")));
        vaNumber = prefix + "1" + String.format("%06d", n);
        chargeService.create(consumer, new CreateChargeRequest(
                code + "-ref", "Student " + n, null, null, ChargeType.CLOSED, new BigDecimal("1000000"), null,
                List.of(new ChargeAccountRequest(code)), null, null,
                payerKeyOf(prefix, vaNumber), slotKeyOf(prefix, vaNumber)));
        return escrow;
    }

    private static String now() {
        return OffsetDateTime.now(ZoneOffset.ofHours(7)).format(SNAP_TS);
    }

    private String token() {
        String ts = now();
        return given().header("X-TIMESTAMP", ts).header("X-CLIENT-KEY", clientId)
                .header("X-SIGNATURE", SnapSignatures.signToken(keys.getPrivate(), clientId, ts))
                .contentType("application/json").body("{\"grantType\":\"client_credentials\"}")
                .when().post(TOKEN).then().statusCode(200).extract().path("accessToken");
    }

    private String inquiryBody() {
        return "{\"partnerServiceId\":\"   97099\",\"customerNo\":\"" + vaNumber + "\",\"virtualAccountNo\":\"  "
                + vaNumber + "\",\"inquiryRequestId\":\"INQ" + n + "\"}";
    }

    private String paymentBody(String amount, String paymentRequestId) {
        return "{\"partnerServiceId\":\"   97099\",\"customerNo\":\"" + vaNumber + "\",\"virtualAccountNo\":\"  "
                + vaNumber + "\",\"paymentRequestId\":\"" + paymentRequestId + "\",\"paidAmount\":{\"value\":\""
                + amount + "\",\"currency\":\"IDR\"},\"trxDateTime\":\"" + now() + "\",\"journalNum\":\"J" + n + "\"}";
    }

    private Response call(String path, String token, String body, String externalId, String timestamp,
                          String signature, String partner) {
        return given().header("Authorization", "Bearer " + token).header("X-TIMESTAMP", timestamp)
                .header("X-SIGNATURE", signature).header("X-PARTNER-ID", partner)
                .header("X-EXTERNAL-ID", externalId).header("CHANNEL-ID", CHANNEL)
                .contentType("application/json").body(body).when().post(path);
    }

    private Response call(String path, String token, String body, String externalId) {
        String ts = now();
        return call(path, token, body, externalId, ts,
                SnapSignatures.signSymmetric(secret, "POST", path, token, body, ts), partnerId);
    }

    @Test
    @SnapSpec({"snap.sec.access-token.endpoint", "snap.sec.access-token.signature",
            "snap.sec.transaction.signature.symmetric", "snap.sec.transaction.headers", "snap.sec.endpoint-url",
            "snap.sec.body-minify", "snap.data.responsecode", "snap.data.va.inquiry", "snap.data.va.payment"})
    void tokenInquiryPayment_thenThePaidBillSaysSo() {
        String token = token();

        call(INQUIRY, token, inquiryBody(), "E-I1-" + n).then().statusCode(200)
                .body("responseCode", equalTo("2002400"))
                .body("virtualAccountData.virtualAccountNo", equalTo("  " + vaNumber))
                .body("virtualAccountData.virtualAccountName", equalTo("Student " + n))
                .body("virtualAccountData.virtualAccountTrxType", equalTo("C"))
                .body("virtualAccountData.totalAmount.value", equalTo("1000000.00"));

        call(PAYMENT, token, paymentBody("1000000.00", "PR-" + n), "E-P1-" + n).then().statusCode(200)
                .body("responseCode", equalTo("2002500"))
                .body("virtualAccountData.virtualAccountName", equalTo("Student " + n))
                .body("virtualAccountData.paymentFlagStatus", equalTo("00"));

        call(INQUIRY, token, inquiryBody(), "E-I2-" + n).then().statusCode(404)
                .body("responseCode", equalTo("4042414"));
    }

    @Test
    @SnapSpec("snap.sec.transaction.signature.asymmetric")
    void anEscrowOnAsymmetricSignaturesVerifiesWithItsPublicKey() {
        setUpEscrow("dsnap-rsa-" + n, SnapSettings.RSA_SHA256, "971", "97");
        String token = token();
        String body = inquiryBody();
        String ts = now();
        String hexSignature = HexFormat.of().formatHex(Base64.getDecoder().decode(
                SnapSignatures.signAsymmetric(keys.getPrivate(), "POST", INQUIRY, body, ts))).toUpperCase(Locale.ROOT);

        call(INQUIRY, token, body, "E-RSA-" + n, ts, hexSignature, partnerId).then().statusCode(200)
                .body("responseCode", equalTo("2002400"));

        // The symmetric form is not accepted on an escrow declared asymmetric.
        String ts2 = now();
        call(INQUIRY, token, body, "E-RSA2-" + n, ts2,
                SnapSignatures.signSymmetric(secret, "POST", INQUIRY, token, body, ts2), partnerId)
                .then().statusCode(401).body("responseCode", equalTo("4012400"));
    }

    @Test
    @SnapSpec("snap.sec.timestamp-format")
    void aTimestampOutsideTheWindowOrWithoutAnOffsetIsRefused() {
        String token = token();
        String body = inquiryBody();
        String stale = OffsetDateTime.now(ZoneOffset.ofHours(7)).minusMinutes(10).format(SNAP_TS);
        call(INQUIRY, token, body, "E-TS1-" + n, stale,
                SnapSignatures.signSymmetric(secret, "POST", INQUIRY, token, body, stale), partnerId)
                .then().statusCode(401).body("responseCode", equalTo("4012400"));

        String noOffset = "2026-11-19T10:00:00";
        call(INQUIRY, token, body, "E-TS2-" + n, noOffset,
                SnapSignatures.signSymmetric(secret, "POST", INQUIRY, token, body, noOffset), partnerId)
                .then().statusCode(400).body("responseCode", equalTo("4002401"));
    }

    @Test
    void anotherPartnerIdIsRefused() {
        String token = token();
        String body = inquiryBody();
        String ts = now();
        call(INQUIRY, token, body, "E-PT-" + n, ts,
                SnapSignatures.signSymmetric(secret, "POST", INQUIRY, token, body, ts), "SOMEONE-ELSE")
                .then().statusCode(401).body("responseCode", equalTo("4012400"));
    }

    @Test
    @SnapSpec("snap.sec.external-id")
    void theSameRequestUnderTheSameExternalIdGetsTheRecordedAnswer() {
        String token = token();
        String body = paymentBody("1000000.00", "PR-R-" + n);
        String ts = now();
        String signature = SnapSignatures.signSymmetric(secret, "POST", PAYMENT, token, body, ts);

        String first = call(PAYMENT, token, body, "E-R-" + n, ts, signature, partnerId)
                .then().statusCode(200).extract().asString();
        String second = call(PAYMENT, token, body, "E-R-" + n, ts, signature, partnerId)
                .then().statusCode(200).extract().asString();

        assertThat(second).isEqualTo(first);
        assertThat(paymentRepository.findAllWithVa().stream()
                .filter(p -> p.getVirtualAccount().getVaNumber().equals(vaNumber))).hasSize(1);
    }

    @Test
    void aDifferentRequestReusingAnExternalIdIsAConflict() {
        String token = token();
        call(INQUIRY, token, inquiryBody(), "E-C-" + n).then().statusCode(200);
        String other = inquiryBody().replace("INQ" + n, "INQ-OTHER");
        call(INQUIRY, token, other, "E-C-" + n).then().statusCode(409)
                .body("responseCode", equalTo("4092400"));
    }

    @Test
    void aRefusedRequestDoesNotSpendItsExternalId() {
        String token = token();
        call(PAYMENT, token, paymentBody("999.00", "PR-F-" + n), "E-F-" + n).then().statusCode(404)
                .body("responseCode", equalTo("4042513"));

        // Before, the id was claimed in its own transaction and this was refused as a conflict forever.
        call(PAYMENT, token, paymentBody("1000000.00", "PR-F-" + n), "E-F-" + n).then().statusCode(200)
                .body("responseCode", equalTo("2002500"));
    }

    @Test
    void aPaymentWithoutAUniqueReferenceIsRefused() {
        String token = token();
        call(PAYMENT, token, paymentBody("1000000.00", ""), "E-NR-" + n).then().statusCode(400)
                .body("responseCode", equalTo("4002502"));
    }

    @Test
    void aMissingMandatoryFieldIsNamed_notReportedAsAnUnknownBill() {
        String token = token();
        for (String field : List.of("partnerServiceId", "customerNo", "virtualAccountNo", "inquiryRequestId")) {
            String body = inquiryBody().replace("\"" + field + "\"", "\"absent\"");
            call(INQUIRY, token, body, "E-MI-" + field + n).then().statusCode(400)
                    .body("responseCode", equalTo("4002402"))
                    .body("responseMessage", equalTo("Invalid Mandatory Field " + field));
        }
        for (String field : List.of("partnerServiceId", "customerNo", "virtualAccountNo", "paymentRequestId",
                "paidAmount", "trxDateTime")) {
            String body = paymentBody("1000000.00", "PR-" + n).replace("\"" + field + "\"", "\"absent\"");
            call(PAYMENT, token, body, "E-MP-" + field + n).then().statusCode(400)
                    .body("responseCode", equalTo("4002502"))
                    .body("responseMessage", equalTo("Invalid Mandatory Field " + field));
        }
    }

    @Test
    void aMalformedFieldIsNamed() {
        String token = token();
        call(INQUIRY, token, inquiryBody().replace("  " + vaNumber, "97A" + vaNumber), "E-FV-" + n)
                .then().statusCode(400).body("responseCode", equalTo("4002401"))
                .body("responseMessage", equalTo("Invalid Field Format virtualAccountNo"));
        call(INQUIRY, token, inquiryBody().replace("   97099", "    97099"), "E-FL-" + n)
                .then().statusCode(400).body("responseMessage", equalTo("Invalid Field Format partnerServiceId"));
        for (String amount : List.of("1000000", "1000000.0", "-1000000.00", "1.000.000,00")) {
            call(PAYMENT, token, paymentBody(amount, "PR-" + n), "E-FA-" + n).then().statusCode(400)
                    .body("responseCode", equalTo("4002501"))
                    .body("responseMessage", equalTo("Invalid Field Format paidAmount.value"));
        }
        call(PAYMENT, token, paymentBody("1000000.00", "PR-" + n).replace("IDR", "USD"), "E-FC-" + n)
                .then().statusCode(400).body("responseMessage", equalTo("Invalid Field Format paidAmount.currency"));
    }

    /**
     * Nothing makes a client id unique across escrows: a bank issues its own, and a replaced
     * escrow keeps its id while disabled. A second row with the same id must not cost the SNAP
     * escrow its tokens — the lookup used to fail on finding two, and the bank got a 500.
     */
    @Test
    void anotherEscrowWithTheSameClientId_doesNotStopTheTokenBeingIssued() {
        escrowService.create(new EscrowAccountRequest("dsnap-samecid-" + n, "demo", HostingModel.SELF_HOSTED,
                TransportProtocol.REST_JSON, AuthScheme.PROPRIETARY, EscrowEnvironment.SANDBOX,
                clientId, "s", null, null, null, null, null, null,
                "970900111", "Operator Settlement", "97099", "973", 10, null, null, null,
                VaAllocationStrategy.PAYER_ENCODED, 1, PayerPadding.LEFT, "", Map.of()));

        assertThat(token()).isNotBlank();
    }

    @Test
    void anotherAdaptersEscrowCannotTakeAToken() {
        // A demo-bank escrow (not SNAP) whose client id and key would otherwise satisfy the signature.
        String code = "dsnap-other-" + n;
        String otherClient = code + "-client";
        escrowService.create(new EscrowAccountRequest(code, "demo", HostingModel.SELF_HOSTED,
                TransportProtocol.REST_JSON, AuthScheme.PROPRIETARY, EscrowEnvironment.SANDBOX,
                otherClient, "s", null, null, null,
                Base64.getEncoder().encodeToString(keys.getPublic().getEncoded()), null, null,
                "970900111", "Operator Settlement", "97099", "972", 10, null, null, null,
                VaAllocationStrategy.PAYER_ENCODED, 1, PayerPadding.LEFT, "", Map.of()));
        String ts = now();
        given().header("X-TIMESTAMP", ts).header("X-CLIENT-KEY", otherClient)
                .header("X-SIGNATURE", SnapSignatures.signToken(keys.getPrivate(), otherClient, ts))
                .contentType("application/json").body("{\"grantType\":\"client_credentials\"}")
                .when().post(TOKEN).then().statusCode(401).body("responseCode", equalTo("4017300"));
    }

    @Test
    void underTheConflictPolicyEveryReuseIsRefused() {
        EscrowAccount escrow = escrowService.list().stream()
                .filter(e -> e.getCode().equals("dsnap-" + n)).findFirst().orElseThrow();
        exchange.run(escrow, "inquiry", "E-CP-" + n, "{}", SnapExchange.Policy.CONFLICT, 200, () -> Map.of("ok", 1));

        assertThatThrownBy(() -> exchange.run(escrow, "inquiry", "E-CP-" + n, "{}", SnapExchange.Policy.CONFLICT,
                200, () -> Map.of("ok", 1)))
                .isInstanceOf(SnapRefusal.class)
                .hasMessage("Conflict");
    }

    @Test
    void theTokenResponseIsTheStandardOne() {
        String ts = now();
        given().header("X-TIMESTAMP", ts).header("X-CLIENT-KEY", clientId)
                .header("X-SIGNATURE", SnapSignatures.signToken(keys.getPrivate(), clientId, ts))
                .contentType("application/json").body("{\"grantType\":\"client_credentials\"}")
                .when().post(TOKEN).then().statusCode(200)
                .body("responseCode", equalTo("2007300"))
                .body("tokenType", equalTo("Bearer"))
                .body("accessToken", notNullValue())
                .body("expiresIn", equalTo("900"));
    }
}
