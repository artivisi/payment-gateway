package com.artivisi.paymentgateway.repository;

import com.artivisi.paymentgateway.entity.WebhookDelivery;
import com.artivisi.paymentgateway.entity.WebhookStatus;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface WebhookDeliveryRepository extends JpaRepository<WebhookDelivery, String> {

    /**
     * Claimable rows for a non-suspended consumer: PENDING and due, or SENDING gone stale
     * (reclaimed after a crash mid-send). Consumer is fetched so the send can read its signing
     * secret outside the claim transaction. Ordered oldest-due first; fairness is applied in code.
     *
     * <p>A row is not claimable while an earlier event of the same charge is still to be delivered
     * (PENDING or SENDING): a charge's events arrive in the order they happened. An earlier event
     * that has FAILED for good does not hold the later ones — it has raised its alert, and
     * replaying it puts it back in front of whatever is still waiting.
     */
    @Query("select d from WebhookDelivery d join fetch d.consumer c "
            + "where c.webhookSuspended = false and ("
            + "  (d.status = :pending and d.nextAttemptAt <= :now) or "
            + "  (d.status = :sending and d.updatedAt < :staleBefore)) "
            + "and not exists (select 1 from WebhookDelivery earlier "
            + "  where earlier.charge = d.charge and earlier.chargeSequence < d.chargeSequence "
            + "  and earlier.status in (:pending, :sending)) "
            + "order by d.nextAttemptAt asc")
    List<WebhookDelivery> findClaimable(@Param("pending") WebhookStatus pending,
                                        @Param("sending") WebhookStatus sending,
                                        @Param("now") Instant now,
                                        @Param("staleBefore") Instant staleBefore,
                                        Pageable pageable);

    /**
     * How many deliveries each consumer has out right now: SENDING and claimed recently enough
     * that the send is still presumed alive. One row per consumer that has any, as
     * {@code [consumerId, count]}.
     */
    @Query("select d.consumer.id, count(d) from WebhookDelivery d "
            + "where d.status = :sending and d.updatedAt >= :staleBefore group by d.consumer.id")
    List<Object[]> countInFlightByConsumer(@Param("sending") WebhookStatus sending,
                                           @Param("staleBefore") Instant staleBefore);

    /** The highest place handed out for a charge so far; null when it has had no event. */
    @Query("select max(d.chargeSequence) from WebhookDelivery d where d.charge.id = :chargeId")
    Long findLastSequence(@Param("chargeId") String chargeId);

    @Query("select d from WebhookDelivery d join fetch d.consumer where d.id = :id")
    Optional<WebhookDelivery> findByIdWithConsumer(@Param("id") String id);

    List<WebhookDelivery> findByConsumerIdAndStatus(String consumerId, WebhookStatus status);

    long countByConsumerIdAndStatus(String consumerId, WebhookStatus status);

    /** Deliveries in a status, newest attempt first, with consumer + charge fetched for the admin view. */
    @Query("select d from WebhookDelivery d join fetch d.consumer c join fetch d.charge "
            + "where d.status = :status order by d.updatedAt desc")
    List<WebhookDelivery> findByStatusWithDetail(@Param("status") WebhookStatus status, Pageable pageable);

    @Query("select d from WebhookDelivery d join fetch d.consumer c join fetch d.charge "
            + "where d.status = :status and c.code = :consumerCode order by d.updatedAt desc")
    List<WebhookDelivery> findByStatusAndConsumerCodeWithDetail(@Param("status") WebhookStatus status,
                                                                @Param("consumerCode") String consumerCode,
                                                                Pageable pageable);

    List<WebhookDelivery> findByChargeIdOrderByCreatedAtAsc(String chargeId);
}
