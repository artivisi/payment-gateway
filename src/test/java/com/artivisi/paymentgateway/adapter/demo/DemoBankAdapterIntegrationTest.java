package com.artivisi.paymentgateway.adapter.demo;

import com.artivisi.paymentgateway.AbstractIntegrationTest;
import com.artivisi.paymentgateway.dto.ChargeAccountRequest;
import com.artivisi.paymentgateway.dto.ConsumerRequest;
import com.artivisi.paymentgateway.dto.CreateChargeRequest;
import com.artivisi.paymentgateway.dto.EscrowAccountRequest;
import com.artivisi.paymentgateway.entity.AuthScheme;
import com.artivisi.paymentgateway.entity.ChargeType;
import com.artivisi.paymentgateway.entity.Consumer;
import com.artivisi.paymentgateway.entity.ConsumerStatus;
import com.artivisi.paymentgateway.entity.EscrowEnvironment;
import com.artivisi.paymentgateway.entity.HostingModel;
import com.artivisi.paymentgateway.entity.PayerPadding;
import com.artivisi.paymentgateway.entity.TransportProtocol;
import com.artivisi.paymentgateway.entity.VaAllocationStrategy;
import com.artivisi.paymentgateway.repository.PaymentRepository;
import com.artivisi.paymentgateway.service.ChargeService;
import com.artivisi.paymentgateway.service.ConsumerService;
import com.artivisi.paymentgateway.service.EscrowAccountService;
import io.restassured.config.JsonConfig;
import io.restassured.config.RestAssuredConfig;
import io.restassured.path.json.config.JsonPathConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.comparesEqualTo;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

/**
 * The whole bank-facing path, end to end, against the invented bank this repository ships.
 *
 * <p>Every real adapter's tests live with that adapter in the private assembly, so these are the
 * public repository's proof that the engine behind them works: inquiry answers what is owed, a
 * payment settles the charge, the amount rule is enforced, a bad signature is refused, and the raw
 * message is kept whatever happens.
 */
class DemoBankAdapterIntegrationTest extends AbstractIntegrationTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final String SECRET = "demo-shared-secret";
    private static final String WHEN = "20260624100000";
    private static final BigDecimal AMOUNT = new BigDecimal("1000000");

    @Autowired PaymentRepository paymentRepository;
    @Autowired com.artivisi.paymentgateway.repository.BankCallbackRepository callbackRepository;
    @Autowired EscrowAccountService escrowService;
    @Autowired ConsumerService consumerService;
    @Autowired ChargeService chargeService;

    private String vaNumber;
    private String billNumber;

    @BeforeEach
    void seed() {
        int n = SEQ.incrementAndGet();
        String escrowCode = "demo-adp-" + n;
        vaNumber = "9200000" + String.format("%03d", n);
        billNumber = "2026070900" + String.format("%06d", n);
        Consumer consumer = consumerService.create(new ConsumerRequest(
                "demoadp-consumer-" + n, "Academic", "demoadp-client-" + n, "secret-" + n,
                "https://hook.example/" + n, ConsumerStatus.ACTIVE));
        escrowService.create(new EscrowAccountRequest(escrowCode, "demo", HostingModel.SELF_HOSTED,
                TransportProtocol.REST_JSON, AuthScheme.PROPRIETARY, EscrowEnvironment.SANDBOX,
                "demo-client", SECRET, null, null, null, null, null, null,
                "920900111", "Operator Settlement", "92099", "920", 10, null, null, null,
                VaAllocationStrategy.PAYER_ENCODED, 1, PayerPadding.RIGHT, "", java.util.Map.of()));
        chargeService.create(consumer, new CreateChargeRequest(
                "demoadp-ref-" + n, "Student", null, null, ChargeType.CLOSED, AMOUNT, null,
                List.of(new ChargeAccountRequest(escrowCode)), "SPP Semester Ganjil", billNumber,
                payerKeyOf("920", vaNumber), slotKeyOf("920", vaNumber)));
    }

    private Map<String, Object> body(String action, String va, BigDecimal amount, String signature) {
        Map<String, Object> m = new HashMap<>();
        m.put("action", action);
        m.put("accountNumber", va);
        m.put("transactionId", "TRX-" + va);
        m.put("transactionTime", WHEN);
        if (amount != null) {
            m.put("amount", amount.toPlainString());
        }
        m.put("signature", signature);
        return m;
    }

    private String sign(String va, BigDecimal amount) {
        return DemoBankSignature.compute(new DemoBankMessages.Request(
                null, va, amount == null ? null : amount.toPlainString(), null, WHEN, null), SECRET);
    }

    /**
     * Payments on this test's VA, read through a query with its account fetched. Walking
     * {@code payment.getVirtualAccount()} from a findAll() would fail: open-in-view is off, so the
     * association is unreadable once the request that loaded it is over.
     */
    private List<com.artivisi.paymentgateway.entity.Payment> paymentsOnTheVa() {
        return paymentRepository.findAllWithVa().stream()
                .filter(p -> p.getVirtualAccount().getVaNumber().equals(vaNumber))
                .toList();
    }

    private io.restassured.response.ValidatableResponse post(Map<String, Object> body) {
        return given()
                .config(RestAssuredConfig.config().jsonConfig(
                        JsonConfig.jsonConfig().numberReturnType(JsonPathConfig.NumberReturnType.BIG_DECIMAL)))
                .contentType("application/json").body(body)
                .when().post("/api/bank/demo").then();
    }

    /**
     * The signature is a hash over the message and the escrow's secret. With no secret recorded the
     * key is whatever the code substitutes for nothing — and anything it substitutes is something a
     * stranger can compute.
     */
    @Test
    void anEscrowWithNoSecret_acceptsNoPayment() {
        int n = SEQ.incrementAndGet();
        String escrowCode = "demo-nosecret-" + n;
        String va = "9210000" + String.format("%03d", n);
        Consumer consumer = consumerService.create(new ConsumerRequest(
                "demoadp-nosecret-" + n, "Academic", "demoadp-nosecret-client-" + n, "secret-" + n,
                "https://hook.example/nosecret-" + n, ConsumerStatus.ACTIVE));
        escrowService.create(new EscrowAccountRequest(escrowCode, "demo", HostingModel.SELF_HOSTED,
                TransportProtocol.REST_JSON, AuthScheme.PROPRIETARY, EscrowEnvironment.SANDBOX,
                "demo-client", null, null, null, null, null, null, null,
                "921900111", "Operator Settlement", "92199", "921", 10, null, null, null,
                VaAllocationStrategy.PAYER_ENCODED, 1, PayerPadding.RIGHT, "", java.util.Map.of()));
        chargeService.create(consumer, new CreateChargeRequest(
                "demoadp-nosecret-ref-" + n, "Student", null, null, ChargeType.CLOSED, AMOUNT, null,
                List.of(new ChargeAccountRequest(escrowCode)), "SPP", "2026070901" + String.format("%06d", n),
                payerKeyOf("921", va), slotKeyOf("921", va)));

        for (String guessedKey : List.of("null", "")) {
            String forged = DemoBankSignature.compute(new DemoBankMessages.Request(
                    null, va, AMOUNT.toPlainString(), null, WHEN, null), guessedKey);
            post(body("payment", va, AMOUNT, forged))
                    .statusCode(200)
                    .body("responseCode", equalTo("63"));
        }

        assertThat(paymentRepository.findAllWithVa().stream()
                .filter(p -> p.getVirtualAccount().getVaNumber().equals(va))).isEmpty();
    }

    /**
     * A payer at another bank keys in the interbank form, and that is what the bank forwards. The
     * adapter has to find the escrow from it before anything else can recognise the number.
     */
    @Test
    void anInquiryByTheInterbankForm_findsTheEscrowAndTheBill() {
        int n = SEQ.incrementAndGet();
        String escrowCode = "demo-interbank-" + n;
        String va = "9220000" + String.format("%03d", n);
        Consumer consumer = consumerService.create(new ConsumerRequest(
                "demoadp-interbank-" + n, "Academic", "demoadp-interbank-client-" + n, "secret-" + n,
                "https://hook.example/interbank-" + n, ConsumerStatus.ACTIVE));
        escrowService.create(new EscrowAccountRequest(escrowCode, "demo", HostingModel.SELF_HOSTED,
                TransportProtocol.REST_JSON, AuthScheme.PROPRIETARY, EscrowEnvironment.SANDBOX,
                "demo-client", SECRET, null, null, null, null, null, null,
                "922900111", "Operator Settlement", "92299", "922", 10, null, null, null,
                VaAllocationStrategy.PAYER_ENCODED, 1, PayerPadding.RIGHT, "88800", java.util.Map.of()));
        String bill = "2026070902" + String.format("%06d", n);
        chargeService.create(consumer, new CreateChargeRequest(
                "demoadp-interbank-ref-" + n, "Student", null, null, ChargeType.CLOSED, AMOUNT, null,
                List.of(new ChargeAccountRequest(escrowCode)), "SPP", bill,
                payerKeyOf("922", va), slotKeyOf("922", va)));
        String interbank = "88800" + va;

        post(body("inquiry", interbank, null, sign(interbank, null)))
                .statusCode(200)
                .body("responseCode", equalTo("00"))
                .body("billNumber", equalTo(bill));
    }

    @Test
    void inquiryAnswersWhatIsStillOwed() {
        post(body("inquiry", vaNumber, null, sign(vaNumber, null)))
                .statusCode(200)
                .body("responseCode", equalTo("00"))
                .body("billNumber", equalTo(billNumber))
                .body("totalAmount", comparesEqualTo(AMOUNT))
                .body("remainingAmount", comparesEqualTo(AMOUNT));
    }

    @Test
    void paymentSettlesTheChargeAndIsRecordedOnce() {
        post(body("payment", vaNumber, AMOUNT, sign(vaNumber, AMOUNT)))
                .statusCode(200)
                .body("responseCode", equalTo("00"))
                .body("paymentReference", notNullValue())
                .body("remainingAmount", comparesEqualTo(BigDecimal.ZERO));

        assertThat(paymentsOnTheVa()).as("one payment, recorded exactly once").hasSize(1);

        // The bill is settled, so the number stops answering: the next inquiry says so in the
        // bank's own "already paid" code, not as an unknown account.
        post(body("inquiry", vaNumber, null, sign(vaNumber, null)))
                .statusCode(200)
                .body("responseCode", equalTo("88"));
    }

    @Test
    void aResentNotificationGetsTheOriginalAnswer() {
        String reference = post(body("payment", vaNumber, AMOUNT, sign(vaNumber, AMOUNT)))
                .body("responseCode", equalTo("00"))
                .extract().path("paymentReference");

        post(body("payment", vaNumber, AMOUNT, sign(vaNumber, AMOUNT)))
                .statusCode(200)
                .body("responseCode", equalTo("00"))
                .body("paymentReference", equalTo(reference));

        assertThat(paymentsOnTheVa()).as("the resend records nothing").hasSize(1);
    }

    @Test
    void aSecondPaymentOnASettledBillIsAlreadyPaid() {
        post(body("payment", vaNumber, AMOUNT, sign(vaNumber, AMOUNT))).body("responseCode", equalTo("00"));

        Map<String, Object> another = body("payment", vaNumber, AMOUNT, sign(vaNumber, AMOUNT));
        another.put("transactionId", "TRX-OTHER-" + vaNumber);
        post(another)
                .statusCode(200)
                .body("responseCode", equalTo("88"));

        assertThat(paymentsOnTheVa()).hasSize(1);
    }

    @Test
    void aClosedBillRefusesAnyAmountButTheExactOne() {
        BigDecimal short_ = new BigDecimal("999999");
        post(body("payment", vaNumber, short_, sign(vaNumber, short_)))
                .statusCode(200)
                .body("responseCode", equalTo("13"));

        assertThat(paymentsOnTheVa())
                .as("a part payment on a closed bill must not be recorded at all").isEmpty();
    }

    @Test
    void aWrongSignatureIsRefusedBeforeAnythingHappens() {
        post(body("payment", vaNumber, AMOUNT, "0".repeat(64)))
                .statusCode(200)
                .body("responseCode", equalTo("63"));

        assertThat(paymentsOnTheVa()).isEmpty();
    }

    @Test
    void anUnknownAccountIsTheBanksAnswerNotAStackTrace() {
        post(body("inquiry", "9299999999", null, sign("9299999999", null)))
                .statusCode(200)
                .body("responseCode", equalTo("14"));
    }

    @Test
    void theRawMessageIsKeptEvenWhenTheAnswerIsARefusal() {
        long before = callbackRepository.count();
        post(body("payment", vaNumber, AMOUNT, "0".repeat(64))).statusCode(200);
        assertThat(callbackRepository.count())
                .as("what the bank sent is a fact worth keeping whatever we made of it")
                .isEqualTo(before + 1);
    }

    /**
     * Which field is the signature, and which carry the number and the reference, is the adapter's
     * to say. The recorder once knew one bank's names for them: every other bank's signature was
     * stored as sent, and its messages could not be found by number or reference.
     */
    @Test
    void theRecordHoldsNoSignature_andCanBeFoundByNumberAndReference() {
        String signature = sign(vaNumber, null);
        post(body("inquiry", vaNumber, null, signature)).statusCode(200);

        var recorded = recordedForThisVa();
        assertThat(recorded.getPayload()).doesNotContain(signature);
        assertThat(recorded.getAction()).isEqualTo("inquiry");
        assertThat(recorded.getVaNumber()).isEqualTo(vaNumber);
        assertThat(recorded.getBankReference()).isEqualTo("TRX-" + vaNumber);
        assertThat(recorded.getUnknownFields()).isNull();
    }

    @Test
    void theSourceAddressIsKeptWithTheMessage() {
        post(body("inquiry", vaNumber, null, sign(vaNumber, null))).statusCode(200);

        assertThat(recordedForThisVa().getSourceIp())
                .as("the proxy log that also holds it rotates long before anyone disputes a payment")
                .isEqualTo("127.0.0.1");
    }

    @Test
    void behindTheTrustedProxyTheSourceIsTheBanksAddressNotTheProxys() {
        // The same address the allowlist checked: nginx forwards the caller, and recording the
        // proxy's own loopback instead would make every row say the payment came from ourselves.
        given().header("X-Forwarded-For", "203.0.113.7")
                .contentType("application/json").body(body("inquiry", vaNumber, null, sign(vaNumber, null)))
                .when().post("/api/bank/demo").then().statusCode(200);

        assertThat(recordedForThisVa().getSourceIp()).isEqualTo("203.0.113.7");
    }

    private com.artivisi.paymentgateway.entity.BankCallback recordedForThisVa() {
        return callbackRepository.findAll().stream()
                .filter(c -> c.getPayload().contains("\"TRX-" + vaNumber + "\""))
                .reduce((first, second) -> second)
                .orElseThrow();
    }
}
