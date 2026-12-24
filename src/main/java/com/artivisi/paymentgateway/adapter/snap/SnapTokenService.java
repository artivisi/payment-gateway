package com.artivisi.paymentgateway.adapter.snap;

import com.artivisi.paymentgateway.entity.EscrowAccount;
import com.artivisi.paymentgateway.entity.SnapAccessToken;
import com.artivisi.paymentgateway.repository.EscrowAccountRepository;
import com.artivisi.paymentgateway.repository.SnapAccessTokenRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

/**
 * The B2B access token a bank requests before calling transactions. The bank signs the request
 * with its private key; the escrow holds the matching public key. TTL is the standard's 900 s.
 */
@Service
@SnapSpec({"snap.sec.access-token.endpoint", "snap.sec.access-token.signature"})
public class SnapTokenService {

    private static final Logger log = LoggerFactory.getLogger(SnapTokenService.class);

    public static final long TTL_SECONDS = 900;

    private final SnapAccessTokenRepository tokens;
    private final EscrowAccountRepository escrows;
    private final SecureRandom random = new SecureRandom();

    public SnapTokenService(SnapAccessTokenRepository tokens, EscrowAccountRepository escrows) {
        this.tokens = tokens;
        this.escrows = escrows;
    }

    /**
     * Issues a token to the escrow whose client id signed the request, if that escrow belongs to the
     * adapter asking. Refuses an unknown client, another adapter's escrow, a disabled escrow, a bad
     * signature and a timestamp outside the window alike, with the same 401: telling them apart
     * would help someone probing for client ids.
     *
     * <p>Scoped by provider because every SNAP adapter serves the same token path shape. Without it,
     * one bank's client could take a token from another adapter's endpoint and call its services.
     */
    @Transactional
    public SnapAccessToken issue(String provider, String clientId, String timestamp, String signature) {
        EscrowAccount escrow = clientId == null ? null : soleEnabledEscrow(provider, clientId);
        if (escrow == null || !SnapSignatures.verifyToken(escrow.getPublicKey(), clientId, timestamp, signature)) {
            throw new SnapRefusal(401, "00", "Unauthorized. Signature");
        }
        SnapGuard.requireWithinWindow(escrow, timestamp);
        SnapAccessToken token = new SnapAccessToken();
        token.setEscrowAccount(escrow);
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        token.setAccessToken(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes));
        token.setExpiresAt(Instant.now().plusSeconds(TTL_SECONDS));
        return tokens.save(token);
    }

    /**
     * The one enabled escrow of this provider with this client id, or null.
     *
     * <p>Two is refused like none, and logged: which escrow a token belongs to decides whose
     * payments it may post, and that is not something to pick. The log names the escrows so an
     * operator can disable one; the bank sees the same 401 as for an unknown client.
     */
    private EscrowAccount soleEnabledEscrow(String provider, String clientId) {
        List<EscrowAccount> matches = escrows.findByProviderAndClientIdAndEnabledTrue(provider, clientId);
        if (matches.size() > 1) {
            log.error("SNAP token refused: {} enabled {} escrows share one client id: {}", matches.size(), provider,
                    matches.stream().map(EscrowAccount::getCode).toList());
            return null;
        }
        return matches.isEmpty() ? null : matches.getFirst();
    }

    @Transactional(readOnly = true)
    public Optional<EscrowAccount> resolve(String provider, String accessToken) {
        if (accessToken == null) {
            return Optional.empty();
        }
        return tokens.findByAccessToken(accessToken)
                .filter(t -> t.getExpiresAt().isAfter(Instant.now()))
                .map(SnapAccessToken::getEscrowAccount)
                .filter(EscrowAccount::isEnabled)
                .filter(e -> e.getProvider().equals(provider));
    }
}
