package com.artivisi.paymentgateway.entity;

import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UuidGenerator;

import java.time.Instant;
import java.time.LocalDate;

/**
 * A consumed SNAP X-EXTERNAL-ID, per escrow, service and day (Asia/Jakarta), written in the same
 * transaction as the work it guards and carrying that work's response.
 */
@Getter
@Setter
@Entity
@Table(name = "snap_external_id")
public class SnapExternalId {

    @Id
    @UuidGenerator
    private String id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "id_escrow_account")
    private EscrowAccount escrowAccount;

    private String externalId;

    private String serviceName;

    private LocalDate transactionDate;

    /** SHA-256 of the request body; tells a repeat of this request from another reusing the id. */
    private String requestHash;

    /** What the guarded work answered, recorded in the same transaction as the work. */
    private Integer responseStatus;

    private String responseBody;

    @CreationTimestamp
    private Instant createdAt;
}
