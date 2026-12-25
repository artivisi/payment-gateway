package com.artivisi.paymentgateway.service;

import com.artivisi.paymentgateway.AbstractIntegrationTest;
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
import com.artivisi.paymentgateway.exception.VaNumberBusyException;
import com.artivisi.paymentgateway.repository.ChargeRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;

/**
 * Two requests for the same charge, where the first commits between the second's two reads.
 *
 * <p>The second request then finds no charge under its reference and, a moment later, finds the
 * number it was about to allocate held by exactly that charge. Run as a real race this shows up
 * only on a slow machine, so the first read's miss is staged here instead.
 */
class ChargeCreateLateCommitIntegrationTest extends AbstractIntegrationTest {

    @Autowired EscrowAccountService escrowService;
    @Autowired ConsumerService consumerService;
    @Autowired ChargeService chargeService;
    @MockitoSpyBean ChargeRepository chargeRepository;

    private Consumer consumer(String suffix) {
        return consumerService.create(new ConsumerRequest(
                "latecommit-consumer-" + suffix, "Academic", "latecommit-client-" + suffix, "secret-" + suffix,
                "https://hook.example/latecommit-" + suffix, ConsumerStatus.ACTIVE));
    }

    private EscrowAccount escrow() {
        return escrowService.create(new EscrowAccountRequest("latecommit", "demo",
                HostingModel.SELF_HOSTED, TransportProtocol.REST_JSON, AuthScheme.PROPRIETARY,
                EscrowEnvironment.SANDBOX, null, null, null, null, null, null, null, null,
                "930900222", "Operator Settlement", "93098", "931", 10, null, null, null,
                VaAllocationStrategy.PAYER_ENCODED, 1, PayerPadding.RIGHT, "", java.util.Map.of()));
    }

    private static CreateChargeRequest request(String reference, EscrowAccount escrow) {
        return new CreateChargeRequest(reference, "Student", null, null, ChargeType.CLOSED,
                new BigDecimal("750000"), null, List.of(new ChargeAccountRequest(escrow.getCode())),
                null, null, "000001", "1");
    }

    @Test
    void aRepeatThatMissedTheFirstCommit_isAnsweredWithTheCharge_notWithItsOwnNumberConflict() {
        EscrowAccount escrow = escrow();
        Consumer owner = consumer("a");
        CreateChargeRequest same = request("latecommit-ref-1", escrow);
        String chargeId = chargeService.create(owner, same).response().id();

        // The second request's first read happens before the first request has committed.
        // Only that one: the stub removes itself, and every later read reaches the database.
        doAnswer(invocation -> {
            reset(chargeRepository);
            return Optional.empty();
        }).when(chargeRepository).findByConsumerIdAndConsumerReference(any(), any());
        ChargeService.CreateChargeOutcome repeated = chargeService.create(owner, same);

        assertThat(repeated.created()).isFalse();
        assertThat(repeated.response().id()).isEqualTo(chargeId);

        // A different bill on the same number is still a conflict, and still names its holder.
        assertThatThrownBy(() -> chargeService.create(owner, request("latecommit-ref-2", escrow)))
                .isInstanceOf(VaNumberBusyException.class)
                .hasMessageContaining("latecommit-ref-1");
    }
}
