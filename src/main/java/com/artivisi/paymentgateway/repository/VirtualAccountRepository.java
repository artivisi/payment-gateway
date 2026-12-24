package com.artivisi.paymentgateway.repository;

import com.artivisi.paymentgateway.entity.VirtualAccount;
import com.artivisi.paymentgateway.entity.VirtualAccountStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface VirtualAccountRepository extends JpaRepository<VirtualAccount, String> {

    /** All generations of a (reusable) number, newest first — at most one is ACTIVE. */
    List<VirtualAccount> findByEscrowAccountIdAndVaNumberOrderByCreatedAtDesc(
            String escrowAccountId, String vaNumber);

    boolean existsByEscrowAccountIdAndVaNumber(String escrowAccountId, String vaNumber);

    /** VAs whose number or stored interbank form is {@code number}, newest first. */
    @Query("""
            select va from VirtualAccount va
            where va.escrowAccount.id = :escrowAccountId
              and (va.vaNumber = :number or va.interbankVaNumber = :number)
            order by va.createdAt desc
            """)
    List<VirtualAccount> findByEitherForm(@Param("escrowAccountId") String escrowAccountId,
                                          @Param("number") String number);

    Optional<VirtualAccount> findByEscrowAccountIdAndVaNumberAndStatus(
            String escrowAccountId, String vaNumber, VirtualAccountStatus status);

    long countByEscrowAccountId(String escrowAccountId);

    List<VirtualAccount> findByChargeId(String chargeId);

    /** Every VA of several charges at once — for list screens that would otherwise query per row. */
    List<VirtualAccount> findByChargeIdIn(List<String> chargeIds);

    @Query("select v from VirtualAccount v join fetch v.escrowAccount where v.charge.id = :chargeId")
    List<VirtualAccount> findByChargeIdWithEscrow(@Param("chargeId") String chargeId);

    @Query("select v from VirtualAccount v join fetch v.escrowAccount "
            + "where v.charge.id in :chargeIds and v.status = :status")
    List<VirtualAccount> findByChargeIdInAndStatusWithEscrow(@Param("chargeIds") List<String> chargeIds,
                                                              @Param("status") VirtualAccountStatus status);

    long countByChargeIdAndStatus(String chargeId, VirtualAccountStatus status);
}
