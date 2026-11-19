package com.artivisi.paymentgateway.adapter.snap;

import com.artivisi.paymentgateway.entity.EscrowAccount;
import com.artivisi.paymentgateway.entity.SnapExternalId;
import com.artivisi.paymentgateway.repository.SnapExternalIdRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Runs one SNAP transaction under its {@code X-EXTERNAL-ID}: the claim, the work and the recorded
 * response commit together or not at all.
 *
 * <p>Before, the claim committed on its own before the work ran, so a request whose processing then
 * failed had its id spent and the bank's retry was refused forever. Now a failed request leaves no
 * claim: a {@link RuntimeException} from the work, including a business refusal, rolls the claim back
 * with everything else and propagates to the adapter, which maps it to the bank's code.
 *
 * <p>A repeat of an id already claimed today is answered by the bank's {@link Policy}. The standard
 * calls it a conflict; a bank that resends a notification it saw no answer to may expect the
 * original answer instead. The adapter declares which, since only the bank's own behaviour decides it.
 */
@Component
@SnapSpec("snap.sec.external-id")
public class SnapExchange {

    /** The SNAP day: the standard is Indonesian and "the same day" means the same day in WIB. */
    static final ZoneId SNAP_ZONE = ZoneId.of("Asia/Jakarta");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public enum Policy {
        /** Any reuse of an id today is refused: SNAP's 409 Conflict. */
        CONFLICT,
        /** The same request again gets the recorded response; a different body reusing the id is a conflict. */
        REPLAY
    }

    /** A response ready to send: HTTP status and the serialized JSON body. */
    public record Reply(int status, String body) {
    }

    private final SnapExternalIdRepository claims;
    private final TransactionTemplate transaction;

    public SnapExchange(SnapExternalIdRepository claims, PlatformTransactionManager transactionManager) {
        this.claims = claims;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    /**
     * @param work produces the success response object; throws to refuse. It runs in this exchange's
     *             transaction, so the services it calls join it.
     */
    public Reply run(EscrowAccount escrow, String service, String externalId, String rawBody,
                     Policy policy, int successStatus, Supplier<Object> work) {
        String hash = SnapSignatures.sha256HexLower(rawBody);
        LocalDate day = LocalDate.now(SNAP_ZONE);
        try {
            return transaction.execute(status -> {
                Optional<SnapExternalId> existing = claims
                        .findByEscrowAccountIdAndTransactionDateAndServiceNameAndExternalId(
                                escrow.getId(), day, service, externalId);
                if (existing.isPresent()) {
                    return repeat(existing.get(), hash, policy);
                }
                SnapExternalId claim = new SnapExternalId();
                claim.setEscrowAccount(escrow);
                claim.setExternalId(externalId);
                claim.setServiceName(service);
                claim.setTransactionDate(day);
                claim.setRequestHash(hash);
                // Flushed first: a concurrent duplicate blocks on the unique index here, before any
                // work, and fails when this transaction commits.
                claims.saveAndFlush(claim);

                String body = JSON.writeValueAsString(work.get());
                claim.setResponseStatus(successStatus);
                claim.setResponseBody(body);
                return new Reply(successStatus, body);
            });
        } catch (DataIntegrityViolationException e) {
            // Lost the race to an identical id: answer as a repeat of the winner.
            return transaction.execute(status -> repeat(claims
                    .findByEscrowAccountIdAndTransactionDateAndServiceNameAndExternalId(
                            escrow.getId(), day, service, externalId)
                    .orElseThrow(() -> e), hash, policy));
        }
    }

    private static Reply repeat(SnapExternalId claim, String hash, Policy policy) {
        if (policy == Policy.REPLAY && hash.equals(claim.getRequestHash()) && claim.getResponseBody() != null) {
            return new Reply(claim.getResponseStatus(), claim.getResponseBody());
        }
        throw new SnapRefusal(409, "00", "Conflict");
    }
}
