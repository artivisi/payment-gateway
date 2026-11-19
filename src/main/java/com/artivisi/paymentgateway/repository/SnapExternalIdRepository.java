package com.artivisi.paymentgateway.repository;

import com.artivisi.paymentgateway.entity.SnapExternalId;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDate;
import java.util.Optional;

public interface SnapExternalIdRepository extends JpaRepository<SnapExternalId, String> {

    Optional<SnapExternalId> findByEscrowAccountIdAndTransactionDateAndServiceNameAndExternalId(
            String escrowAccountId, LocalDate transactionDate, String serviceName, String externalId);
}
