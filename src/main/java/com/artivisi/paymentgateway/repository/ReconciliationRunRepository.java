package com.artivisi.paymentgateway.repository;

import com.artivisi.paymentgateway.entity.ReconciliationRun;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

public interface ReconciliationRunRepository extends JpaRepository<ReconciliationRun, String> {

    @Query("select r from ReconciliationRun r join fetch r.escrowAccount order by r.createdAt desc")
    List<ReconciliationRun> findRecentWithEscrow(Pageable pageable);

    @Query("""
            select r.period from ReconciliationRun r
            where r.escrowAccount.id = :escrowId and r.source = 'PULL' and r.status = 'COMPLETED'
              and r.period >= :from""")
    List<LocalDate> findCompletedPullPeriods(@Param("escrowId") String escrowId, @Param("from") LocalDate from);

    /** Escrow-days whose pull failed and has not succeeded since. */
    @Query("""
            select count(distinct concat(r.escrowAccount.id, '|', cast(r.period as string)))
            from ReconciliationRun r
            where r.source = 'PULL' and r.status = 'FAILED' and r.startedAt >= :since
              and not exists (select 1 from ReconciliationRun ok
                              where ok.escrowAccount.id = r.escrowAccount.id and ok.period = r.period
                                and ok.source = 'PULL' and ok.status = 'COMPLETED')""")
    long countUnresolvedFailedPulls(@Param("since") Instant since);

    @Query("select r from ReconciliationRun r join fetch r.escrowAccount where r.id = :id")
    Optional<ReconciliationRun> findByIdWithEscrow(@Param("id") String id);
}
