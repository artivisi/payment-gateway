package com.artivisi.paymentgateway.dto;

import com.artivisi.paymentgateway.entity.AuthScheme;
import com.artivisi.paymentgateway.entity.EscrowAccount;
import com.artivisi.paymentgateway.entity.EscrowEnvironment;
import com.artivisi.paymentgateway.entity.HostingModel;
import com.artivisi.paymentgateway.entity.PayerPadding;
import com.artivisi.paymentgateway.entity.VaAllocationStrategy;
import com.artivisi.paymentgateway.entity.TransportProtocol;

import java.time.Instant;

/**
 * Escrow view for the admin API. Deliberately omits {@code clientSecret} and {@code privateKey} —
 * secrets are never returned. Adapter settings are reported by key only: which of them are secret is
 * the adapter's knowledge, and a response that never carries a value cannot leak one.
 */
public record EscrowAccountResponse(
        String id,
        String code,
        String provider,
        HostingModel hostingModel,
        TransportProtocol transport,
        AuthScheme authScheme,
        EscrowEnvironment activeEnvironment,
        String clientId,
        String partnerId,
        String channelId,
        String publicKey,
        String sandboxBaseUrl,
        String productionBaseUrl,
        String settlementAccountNumber,
        String settlementAccountName,
        String companyId,
        String vaPrefix,
        Integer vaDigitLength,
        String merchantTag,
        String institutionTag,
        java.math.BigDecimal settlementFee,
        VaAllocationStrategy allocationStrategy,
        Integer slotDigits,
        PayerPadding payerPadding,
        String interbankPrefix,
        java.util.List<String> adapterSettingKeys,
        Instant createdAt,
        Instant updatedAt
) {
    public static EscrowAccountResponse from(EscrowAccount e) {
        return new EscrowAccountResponse(
                e.getId(), e.getCode(), e.getProvider(), e.getHostingModel(), e.getTransport(),
                e.getAuthScheme(), e.getActiveEnvironment(), e.getClientId(), e.getPartnerId(),
                e.getChannelId(), e.getPublicKey(), e.getSandboxBaseUrl(), e.getProductionBaseUrl(),
                e.getSettlementAccountNumber(), e.getSettlementAccountName(), e.getCompanyId(),
                e.getVaPrefix(), e.getVaDigitLength(), e.getMerchantTag(), e.getInstitutionTag(), e.getSettlementFee(),
                e.getAllocationStrategy(), e.getSlotDigits(), e.getPayerPadding(), e.getInterbankPrefix(),
                e.getAdapterSettings().keySet().stream().sorted().toList(),
                e.getCreatedAt(), e.getUpdatedAt());
    }
}
