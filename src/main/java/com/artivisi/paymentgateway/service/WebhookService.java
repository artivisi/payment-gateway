package com.artivisi.paymentgateway.service;

import com.artivisi.paymentgateway.config.WebhookProperties;
import com.artivisi.paymentgateway.entity.Charge;
import com.artivisi.paymentgateway.entity.Payment;
import com.artivisi.paymentgateway.entity.WebhookDelivery;
import com.artivisi.paymentgateway.entity.WebhookEventType;
import com.artivisi.paymentgateway.entity.WebhookStatus;
import com.artivisi.paymentgateway.exception.NotFoundException;
import com.artivisi.paymentgateway.entity.ChargeType;
import com.artivisi.paymentgateway.entity.VirtualAccountStatus;
import com.artivisi.paymentgateway.repository.VirtualAccountRepository;
import com.artivisi.paymentgateway.repository.WebhookDeliveryRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Webhook outbox + delivery bookkeeping. The send itself lives in {@link WebhookSender} and runs
 * outside any transaction; this service only touches the DB, in three short steps:
 * <ul>
 *   <li>{@link #enqueue} — persist a delivery row in the caller's transaction (atomic with the payment).</li>
 *   <li>{@link #claimBatch} — mark a fair batch of due rows SENDING and snapshot them for sending.</li>
 *   <li>{@link #recordResult} — apply a send outcome (delivered / backoff retry / terminal FAILED).</li>
 * </ul>
 * No HTTP call ever holds a DB connection, so a slow consumer cannot exhaust the pool. Fairness and
 * per-consumer concurrency are enforced by the claim cap here plus the dispatcher's per-consumer lanes.
 */
@Service
public class WebhookService {

    private static final Logger log = LoggerFactory.getLogger(WebhookService.class);

    private final WebhookDeliveryRepository repository;
    private final WebhookSender sender;
    private final WebhookProperties properties;
    private final ObjectMapper objectMapper;
    private final AuditService auditService;
    private final VirtualAccountRepository virtualAccountRepository;

    public WebhookService(WebhookDeliveryRepository repository, WebhookSender sender,
                          WebhookProperties properties, ObjectMapper objectMapper, AuditService auditService,
                          VirtualAccountRepository virtualAccountRepository) {
        this.virtualAccountRepository = virtualAccountRepository;
        this.repository = repository;
        this.sender = sender;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.auditService = auditService;
    }

    /**
     * Queue one event for the charge's consumer, numbered after the charge's last.
     *
     * <p>The caller holds the charge's lock: every change to a charge takes it first, and the
     * number is only safe to read-then-take under it. A caller without the lock is refused by
     * {@code uq_webhook_charge_sequence}, not given a duplicate.
     */
    @Transactional
    public void enqueue(Charge charge, Payment payment, WebhookEventType type) {
        Long last = repository.findLastSequence(charge.getId());
        long sequence = last == null ? 1 : last + 1;
        WebhookDelivery delivery = new WebhookDelivery();
        delivery.setChargeSequence(sequence);
        delivery.setConsumer(charge.getConsumer());
        delivery.setCharge(charge);
        delivery.setPayment(payment);
        delivery.setEventType(type);
        delivery.setTargetUrl(charge.getConsumer().getWebhookUrl());
        delivery.setPayload(buildPayload(charge, payment, type, sequence));
        delivery.setStatus(WebhookStatus.PENDING);
        delivery.setAttempts(0);
        delivery.setMaxAttempts(properties.maxAttempts());
        delivery.setNextAttemptAt(Instant.now());
        repository.save(delivery);
    }

    /**
     * Claim a fair batch of due deliveries: flip each to SENDING and return a self-contained send
     * task. At most {@code perConsumerConcurrency} rows per consumer are taken per round so one
     * consumer's backlog cannot monopolize the batch. Suspended consumers are excluded by the query.
     */
    @Transactional
    public List<WebhookSendTask> claimBatch() {
        Instant now = Instant.now();
        Instant staleBefore = now.minusSeconds(properties.staleSendingSeconds());
        int cap = properties.perConsumerConcurrency();
        int batch = properties.batchSize();
        // Over-fetch candidates so the fair cap has rows from multiple consumers to choose among.
        List<WebhookDelivery> candidates = repository.findClaimable(
                WebhookStatus.PENDING, WebhookStatus.SENDING, now, staleBefore,
                PageRequest.of(0, batch * 5));

        // The cap is on what a consumer has in flight, so each starts from what earlier polls left
        // out there. Starting every poll from zero handed a slow consumer a full lane's worth per
        // round; the surplus waited for the lane while marked SENDING, went stale waiting, and
        // was claimed and sent a second time.
        Map<String, Integer> perConsumer = new HashMap<>();
        for (Object[] row : repository.countInFlightByConsumer(WebhookStatus.SENDING, staleBefore)) {
            perConsumer.put((String) row[0], ((Number) row[1]).intValue());
        }
        List<WebhookSendTask> tasks = new ArrayList<>();
        for (WebhookDelivery d : candidates) {
            if (tasks.size() >= batch) {
                break;
            }
            String consumerId = d.getConsumer().getId();
            if (perConsumer.merge(consumerId, 1, Integer::sum) > cap) {
                continue;
            }
            claim(d, now);
            tasks.add(buildTask(d));
        }
        return tasks;
    }

    /**
     * Mark a delivery as out, addressed to wherever its consumer is now.
     *
     * <p>The URL is read at each send, not kept from when the event was queued: deliveries fail
     * because an endpoint moved, an operator corrects the URL and replays them, and a replay to the
     * stored address goes back to where it failed. The row is updated so it says where it went.
     *
     * <p>The timestamp is set by hand because a stale SENDING row being reclaimed changes nothing
     * else, and a row whose timestamp does not move stays stale and is claimed again every poll.
     */
    private void claim(WebhookDelivery delivery, Instant now) {
        delivery.setStatus(WebhookStatus.SENDING);
        delivery.setTargetUrl(delivery.getConsumer().getWebhookUrl());
        delivery.setUpdatedAt(now);
        repository.save(delivery);
    }

    /**
     * Apply a send outcome to one delivery. On terminal failure, logs an alert + records an audit event.
     *
     * <p>Only for a delivery that is still out. One reclaimed as stale while its first send was
     * still in progress is sent twice and reports twice; whichever report arrives second finds the
     * row already settled and must leave it: a late failure put a delivered row back in the queue.
     */
    @Transactional
    public void recordResult(String deliveryId, WebhookSendResult result) {
        WebhookDelivery delivery = repository.findByIdWithConsumer(deliveryId).orElse(null);
        if (delivery == null) {
            return;
        }
        if (delivery.getStatus() != WebhookStatus.SENDING) {
            log.warn("Webhook result ignored: deliveryId={} is {} and no longer SENDING (a duplicate send"
                    + " reported after the first); delivered={} responseCode={}",
                    deliveryId, delivery.getStatus(), result.delivered(), result.responseCode());
            return;
        }
        if (result.delivered()) {
            delivery.setStatus(WebhookStatus.DELIVERED);
            delivery.setLastResponseCode(result.responseCode());
            delivery.setLastError(null);
        } else {
            delivery.setAttempts(delivery.getAttempts() + 1);
            delivery.setLastResponseCode(result.responseCode());
            delivery.setLastError(result.error());
            if (delivery.getAttempts() >= delivery.getMaxAttempts()) {
                delivery.setStatus(WebhookStatus.FAILED);
                alertFailed(delivery);
            } else {
                long backoff = (long) properties.backoffBaseSeconds() * (1L << (delivery.getAttempts() - 1));
                delivery.setStatus(WebhookStatus.PENDING);
                delivery.setNextAttemptAt(Instant.now().plusSeconds(backoff));
            }
        }
        repository.save(delivery);
    }

    /**
     * Synchronous single-delivery send (load → send → record). Used for isolated dispatch in tests;
     * the dispatcher uses {@link #claimBatch} + {@link #recordResult} with per-consumer lanes.
     */
    public void attempt(String deliveryId) {
        WebhookDelivery delivery = repository.findByIdWithConsumer(deliveryId).orElse(null);
        if (delivery == null
                || (delivery.getStatus() != WebhookStatus.PENDING && delivery.getStatus() != WebhookStatus.SENDING)) {
            return;
        }
        claim(delivery, Instant.now());
        WebhookSendResult result = sender.send(buildTask(delivery));
        recordResult(deliveryId, result);
    }

    @Transactional(readOnly = true)
    public long failedCount(String consumerId) {
        return repository.countByConsumerIdAndStatus(consumerId, WebhookStatus.FAILED);
    }

    /** Admin analysis view: deliveries in a status (optionally one consumer), newest attempt first, capped. */
    @Transactional(readOnly = true)
    public List<WebhookDelivery> listByStatus(WebhookStatus status, String consumerCode) {
        var top = PageRequest.of(0, 200);
        return (consumerCode == null || consumerCode.isBlank())
                ? repository.findByStatusWithDetail(status, top)
                : repository.findByStatusAndConsumerCodeWithDetail(status, consumerCode, top);
    }

    /** Ops recovery: requeue a single FAILED delivery. Returns false if it is not in FAILED state. */
    @Transactional
    public boolean replayDelivery(String deliveryId) {
        WebhookDelivery d = repository.findById(deliveryId)
                .orElseThrow(() -> new NotFoundException("Webhook delivery not found: " + deliveryId));
        if (d.getStatus() != WebhookStatus.FAILED) {
            return false;
        }
        d.setStatus(WebhookStatus.PENDING);
        d.setAttempts(0);
        d.setNextAttemptAt(Instant.now());
        d.setLastError(null);
        repository.save(d);
        auditService.record("WEBHOOK_REPLAY", "WebhookDelivery", deliveryId, "single replay");
        return true;
    }

    /** Ops recovery: requeue every FAILED delivery for a consumer (attempts reset, due now). */
    @Transactional
    public int replayFailed(String consumerId) {
        List<WebhookDelivery> failed = repository.findByConsumerIdAndStatus(consumerId, WebhookStatus.FAILED);
        Instant now = Instant.now();
        for (WebhookDelivery d : failed) {
            d.setStatus(WebhookStatus.PENDING);
            d.setAttempts(0);
            d.setNextAttemptAt(now);
            d.setLastError(null);
            repository.save(d);
        }
        if (!failed.isEmpty()) {
            auditService.record("WEBHOOK_REPLAY", "Consumer", consumerId, "requeued=" + failed.size());
        }
        return failed.size();
    }

    private void alertFailed(WebhookDelivery delivery) {
        log.error("Webhook delivery FAILED permanently: deliveryId={} consumer={} charge={} event={} "
                        + "attempts={} lastResponseCode={} lastError={}",
                delivery.getId(), delivery.getConsumer().getCode(), delivery.getCharge().getId(),
                delivery.getEventType(), delivery.getAttempts(), delivery.getLastResponseCode(),
                delivery.getLastError());
        auditService.record("WEBHOOK_DELIVERY_FAILED", "WebhookDelivery", delivery.getId(),
                "consumer=" + delivery.getConsumer().getCode()
                        + " charge=" + delivery.getCharge().getId()
                        + " event=" + delivery.getEventType()
                        + " attempts=" + delivery.getAttempts()
                        + " lastResponseCode=" + delivery.getLastResponseCode());
    }

    private WebhookSendTask buildTask(WebhookDelivery d) {
        return new WebhookSendTask(d.getId(), d.getConsumer().getId(), d.getTargetUrl(), d.getPayload(),
                d.getEventType().name(), d.getConsumer().getClientSecret(), d.getAttempts(), d.getMaxAttempts());
    }

    private String buildPayload(Charge charge, Payment payment, WebhookEventType type, long sequence) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("eventType", type.name());
        body.put("chargeId", charge.getId());
        // Where this event falls among the charge's events, from 1 without gaps, and when it
        // happened. Delivery follows the sequence, but a replayed failure arrives late, and a
        // consumer that keeps the last sequence it applied can tell.
        body.put("sequence", sequence);
        body.put("occurredAt", Instant.now().toString());
        body.put("consumerReference", charge.getConsumerReference());
        body.put("chargeType", charge.getChargeType().name());
        body.put("chargeStatus", charge.getStatus().name());
        body.put("totalAmount", charge.getAmount());
        body.put("cumulativePaid", charge.getCumulativePaid());
        // Null for an OPEN charge: it has no ceiling, so nothing remains of it, and the difference
        // goes negative once payments pass the nominal amount.
        body.put("remainingAmount", charge.getChargeType() == ChargeType.OPEN
                ? null : charge.getAmount().subtract(charge.getCumulativePaid()));
        // How many VAs the charge can be paid through as of this event. Status alone does not say:
        // a charge whose payment was reversed is ACTIVE again, but has no VA if its number had
        // already gone to a newer charge, and the consumer has to issue it a new one.
        body.put("activeVaCount", virtualAccountRepository.countByChargeIdAndStatus(
                charge.getId(), VirtualAccountStatus.ACTIVE));
        if (payment != null) {
            body.put("escrowCode", payment.getVirtualAccount().getEscrowAccount().getCode());
            body.put("vaNumber", payment.getVirtualAccount().getVaNumber());
            // Both forms, because a consumer no longer composes either and a payer may quote the
            // interbank one on a receipt. Null on VAs allocated before the gateway composed numbers.
            body.put("interbankVaNumber", payment.getVirtualAccount().getInterbankVaNumber());
            body.put("bankReference", payment.getBankReference());
            body.put("paymentAmount", payment.getAmount());
        }
        // Jackson 3 (tools.jackson) serialization throws unchecked on failure.
        return objectMapper.writeValueAsString(body);
    }
}
