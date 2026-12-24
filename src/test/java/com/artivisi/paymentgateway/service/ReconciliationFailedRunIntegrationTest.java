package com.artivisi.paymentgateway.service;

import com.artivisi.paymentgateway.AbstractIntegrationTest;
import com.artivisi.paymentgateway.dto.ChargeAccountRequest;
import com.artivisi.paymentgateway.dto.ConsumerRequest;
import com.artivisi.paymentgateway.dto.CreateChargeRequest;
import com.artivisi.paymentgateway.dto.EscrowAccountRequest;
import com.artivisi.paymentgateway.dto.SettlementCredit;
import com.artivisi.paymentgateway.entity.AuthScheme;
import com.artivisi.paymentgateway.entity.ChargeType;
import com.artivisi.paymentgateway.entity.Consumer;
import com.artivisi.paymentgateway.entity.ConsumerStatus;
import com.artivisi.paymentgateway.entity.EscrowAccount;
import com.artivisi.paymentgateway.entity.EscrowEnvironment;
import com.artivisi.paymentgateway.entity.HostingModel;
import com.artivisi.paymentgateway.entity.PayerPadding;
import com.artivisi.paymentgateway.entity.ReconciliationRun;
import com.artivisi.paymentgateway.entity.ReconciliationStatus;
import com.artivisi.paymentgateway.entity.TransportProtocol;
import com.artivisi.paymentgateway.entity.VaAllocationStrategy;
import com.artivisi.paymentgateway.repository.PaymentRepository;
import com.artivisi.paymentgateway.repository.ReconciliationDiscrepancyRepository;
import com.artivisi.paymentgateway.repository.ReconciliationRunRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;

/**
 * A run that dies after it has recovered payments. The recoveries are committed one by one and
 * stay; what must not be lost is the record that this run made them.
 */
class ReconciliationFailedRunIntegrationTest extends AbstractIntegrationTest {

    private static final LocalDate PERIOD = LocalDate.parse("2026-06-25");
    private static final Instant TX_TIME = Instant.parse("2026-06-25T03:00:00Z");

    @Autowired EscrowAccountService escrowService;
    @Autowired ConsumerService consumerService;
    @Autowired ChargeService chargeService;
    @Autowired ReconciliationService reconciliationService;
    @Autowired ReconciliationRunRepository runRepository;
    @Autowired PaymentRepository paymentRepository;
    @MockitoSpyBean ReconciliationDiscrepancyRepository discrepancyRepository;

    @Test
    void aRunThatFailsAfterRecovering_isRecordedAsFailed_withWhatItRecovered() {
        EscrowAccount escrow = escrowService.create(new EscrowAccountRequest("recon-failed-run", "demo",
                HostingModel.SELF_HOSTED, TransportProtocol.REST_JSON, AuthScheme.PROPRIETARY,
                EscrowEnvironment.SANDBOX, null, null, null, null, null, null, null, null,
                "940900111", "Operator Settlement", "94099", "940", 10, null, null, BigDecimal.ZERO,
                VaAllocationStrategy.PAYER_ENCODED, 1, PayerPadding.RIGHT, "", java.util.Map.of()));
        Consumer consumer = consumerService.create(new ConsumerRequest(
                "recon-failed-consumer", "Academic", "recon-failed-client", "secret-recon-failed",
                "https://hook.example/recon-failed", ConsumerStatus.ACTIVE));
        String va = "9400000001";
        String chargeId = chargeService.create(consumer, new CreateChargeRequest(
                "recon-failed-ref", "Student", null, null, ChargeType.CLOSED, new BigDecimal("100000"), null,
                List.of(new ChargeAccountRequest(escrow.getCode())), null, null,
                payerKeyOf("940", va), slotKeyOf("940", va))).response().id();
        doThrow(new IllegalStateException("discrepancies could not be stored"))
                .when(discrepancyRepository).saveAll(anyList());

        assertThatThrownBy(() -> reconciliationService.reconcile(escrow, PERIOD,
                List.of(new SettlementCredit(va, "FAILED-RUN-1", new BigDecimal("100000"), TX_TIME))))
                .hasMessageContaining("discrepancies could not be stored");

        // By charge, not by number: other tests issue the same number on escrows of their own.
        assertThat(paymentRepository.findByChargeIdWithVa(chargeId))
                .as("the recovery committed on its own and stays").hasSize(1);
        List<ReconciliationRun> runs = runRepository.findAll().stream()
                .filter(r -> r.getPeriod().equals(PERIOD) && r.getError() != null
                        && r.getStatus() == ReconciliationStatus.FAILED
                        && r.getError().contains("discrepancies could not be stored"))
                .toList();
        assertThat(runs).singleElement().satisfies(run -> {
            assertThat(run.getStatus()).isEqualTo(ReconciliationStatus.FAILED);
            assertThat(run.getRecoveredCount()).isEqualTo(1);
            assertThat(run.getFinishedAt()).isNotNull();
        });
    }
}
