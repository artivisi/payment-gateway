package com.artivisi.paymentgateway.service;

import com.artivisi.paymentgateway.AbstractIntegrationTest;
import com.artivisi.paymentgateway.dto.ChargeAccountRequest;
import com.artivisi.paymentgateway.dto.ConsumerRequest;
import com.artivisi.paymentgateway.dto.CreateChargeRequest;
import com.artivisi.paymentgateway.dto.EscrowAccountRequest;
import com.artivisi.paymentgateway.dto.InquiryResult;
import com.artivisi.paymentgateway.entity.AuthScheme;
import com.artivisi.paymentgateway.entity.ChargeStatus;
import com.artivisi.paymentgateway.entity.ChargeType;
import com.artivisi.paymentgateway.entity.Consumer;
import com.artivisi.paymentgateway.entity.ConsumerStatus;
import com.artivisi.paymentgateway.entity.EscrowAccount;
import com.artivisi.paymentgateway.entity.EscrowEnvironment;
import com.artivisi.paymentgateway.entity.HostingModel;
import com.artivisi.paymentgateway.entity.PayerPadding;
import com.artivisi.paymentgateway.entity.TransportProtocol;
import com.artivisi.paymentgateway.entity.VaAllocationStrategy;
import com.artivisi.paymentgateway.entity.WebhookDelivery;
import com.artivisi.paymentgateway.repository.ChargeRepository;
import com.artivisi.paymentgateway.repository.WebhookDeliveryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An OPEN charge has no ceiling, so it has no "remaining". Its amount is a figure to show the
 * payer; subtracting what has been paid from it gave a number that went negative once payments
 * passed it, and that number was offered to banks as the bill, sent to consumers, and added into
 * the outstanding total.
 */
class OpenChargeAmountsIntegrationTest extends AbstractIntegrationTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final BigDecimal NOMINAL = new BigDecimal("100000");

    @Autowired EscrowAccountService escrowService;
    @Autowired ConsumerService consumerService;
    @Autowired ChargeService chargeService;
    @Autowired PaymentApplicationService paymentService;
    @Autowired InquiryService inquiryService;
    @Autowired ChargeRepository chargeRepository;
    @Autowired WebhookDeliveryRepository webhookRepository;

    private EscrowAccount escrow;
    private Consumer consumer;
    private String vaNumber;
    private int n;

    @BeforeEach
    void seed() {
        n = SEQ.incrementAndGet();
        escrow = escrowService.create(new EscrowAccountRequest("openamt-" + n, "demo", HostingModel.SELF_HOSTED,
                TransportProtocol.REST_JSON, AuthScheme.PROPRIETARY, EscrowEnvironment.SANDBOX,
                null, null, null, null, null, null, null, null,
                "960900111", "Operator Settlement", "96099", "960", 10, null, null, null,
                VaAllocationStrategy.PAYER_ENCODED, 1, PayerPadding.RIGHT, "", Map.of()));
        consumer = consumerService.create(new ConsumerRequest("openamt-consumer-" + n, "Donations",
                "openamt-client-" + n, "secret-" + n, "https://hook.example/openamt-" + n, ConsumerStatus.ACTIVE));
        vaNumber = "960100000" + (n % 10);
    }

    private String openChargePaidPastItsNominal() {
        String id = chargeService.create(consumer, new CreateChargeRequest("openamt-ref-" + n, "Donor", null, null,
                ChargeType.OPEN, NOMINAL, null, List.of(new ChargeAccountRequest(escrow.getCode())), null, null,
                payerKeyOf("960", vaNumber), slotKeyOf("960", vaNumber))).response().id();
        for (int i = 1; i <= 3; i++) {
            paymentService.apply(escrow, vaNumber, new BigDecimal("50000"), "OPENAMT-" + n + "-" + i, Instant.now());
        }
        return id;
    }

    @Test
    void inquiryOffersTheNominalAmount_howeverMuchHasBeenPaid() {
        openChargePaidPastItsNominal();

        InquiryResult result = inquiryService.inquire(escrow, vaNumber);

        assertThat(result.payableAmount()).isEqualByComparingTo(NOMINAL);
        assertThat(result.cumulativePaid()).isEqualByComparingTo("150000");
        assertThat(result.remainingAmount()).as("an OPEN charge has none").isNull();
    }

    @Test
    void theWebhookStatesNoRemainingAmount() {
        String chargeId = openChargePaidPastItsNominal();

        WebhookDelivery last = webhookRepository.findByChargeIdOrderByCreatedAtAsc(chargeId).getLast();
        JsonNode payload = new ObjectMapper().readTree(last.getPayload());

        assertThat(payload.has("remainingAmount")).isTrue();
        assertThat(payload.get("remainingAmount").isNull()).isTrue();
        assertThat(payload.get("cumulativePaid").decimalValue()).isEqualByComparingTo("150000");
    }

    @Test
    void theOutstandingTotalCountsOnlyBillsThatCanBeSettled() {
        BigDecimal before = chargeRepository.sumOutstanding(List.of(ChargeStatus.ACTIVE));

        openChargePaidPastItsNominal();

        assertThat(chargeRepository.sumOutstanding(List.of(ChargeStatus.ACTIVE))).isEqualByComparingTo(before);
    }
}
