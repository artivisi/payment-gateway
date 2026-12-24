package com.artivisi.paymentgateway.service;

import com.artivisi.paymentgateway.adapter.spi.SettlementSource;
import com.artivisi.paymentgateway.dto.SettlementCredit;
import com.artivisi.paymentgateway.entity.EscrowAccount;
import com.artivisi.paymentgateway.entity.ReconciliationRun;
import com.artivisi.paymentgateway.entity.ReconciliationStatus;
import com.artivisi.paymentgateway.exception.InvalidRequestException;
import com.artivisi.paymentgateway.repository.EscrowAccountRepository;
import com.artivisi.paymentgateway.repository.ReconciliationRunRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeoutException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Future;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ExecutionException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Reconciles against a transaction list the gateway fetches from the bank itself, every night and on
 * request, for each enabled escrow whose provider has a {@link SettlementSource}.
 *
 * <p><b>Always report-only.</b> A pulled list is the bank's transaction list, not proof of settlement,
 * and nobody looks at it before it is used. Creating payments from it unattended would let one change
 * in the bank's reference format write duplicates into the ledger overnight. Recovery stays with the
 * import, where an operator chooses it.
 */
@Service
public class SettlementPullService {

    private static final Logger log = LoggerFactory.getLogger(SettlementPullService.class);

    private final Map<String, SettlementSource> byProvider;
    private final EscrowAccountRepository escrowAccounts;
    private final ReconciliationRunRepository runs;
    private final ReconciliationService reconciliationService;
    private final int catchUpDays;
    private final Duration fetchTimeout;

    public SettlementPullService(ObjectProvider<SettlementSource> sources,
                                 EscrowAccountRepository escrowAccounts,
                                 ReconciliationRunRepository runs,
                                 ReconciliationService reconciliationService,
                                 @Value("${gateway.reconciliation.pull.catch-up-days}") int catchUpDays,
                                 @Value("${gateway.reconciliation.pull.fetch-timeout-seconds}") int fetchTimeoutSeconds) {
        if (fetchTimeoutSeconds <= 0) {
            throw new IllegalStateException("gateway.reconciliation.pull.fetch-timeout-seconds must be positive; got "
                    + fetchTimeoutSeconds);
        }
        this.fetchTimeout = Duration.ofSeconds(fetchTimeoutSeconds);
        // toMap refuses two sources for one provider.
        this.byProvider = sources.stream()
                .collect(Collectors.toMap(SettlementSource::provider, Function.identity()));
        this.escrowAccounts = escrowAccounts;
        this.runs = runs;
        this.reconciliationService = reconciliationService;
        this.catchUpDays = catchUpDays;
    }

    /** Enabled escrows whose transactions can be fetched. */
    public List<EscrowAccount> pullableEscrows() {
        return escrowAccounts.findByEnabledTrue().stream()
                .filter(e -> byProvider.containsKey(e.getProvider()))
                .toList();
    }

    @Scheduled(cron = "${gateway.reconciliation.pull.cron}", zone = "Asia/Jakarta")
    public void pullOutstanding() {
        pullOutstanding(LocalDate.now(ReconciliationService.SETTLEMENT_ZONE));
    }

    /**
     * Pulls every finished day in the catch-up window that has no completed pull, oldest first, so a
     * night the bank or this application was down is picked up by the next one.
     */
    void pullOutstanding(LocalDate today) {
        LocalDate from = today.minusDays(catchUpDays);
        for (EscrowAccount escrow : pullableEscrows()) {
            Set<LocalDate> done = Set.copyOf(runs.findCompletedPullPeriods(escrow.getId(), from));
            for (LocalDate period = from; period.isBefore(today); period = period.plusDays(1)) {
                if (done.contains(period)) {
                    continue;
                }
                // Stop at the first failure: the cause is almost always the login or the bank being
                // down, and repeating a refused login for each day is how an account gets locked.
                if (pull(escrow, period).getStatus() == ReconciliationStatus.FAILED) {
                    break;
                }
            }
        }
    }

    /** Pulls one day. A fetch or reconciliation failure is returned as a FAILED run, not thrown. */
    public ReconciliationRun pull(EscrowAccount escrow, LocalDate period) {
        SettlementSource source = byProvider.get(escrow.getProvider());
        if (source == null) {
            throw new InvalidRequestException("provider '" + escrow.getProvider() + "' of escrow "
                    + escrow.getCode() + " has no settlement source; import a file instead");
        }
        if (!period.isBefore(LocalDate.now(ReconciliationService.SETTLEMENT_ZONE))) {
            throw new InvalidRequestException("period " + period
                    + " is not over yet; a pull covers a finished day");
        }
        Instant startedAt = Instant.now();
        try {
            // Outside any transaction: a slow bank must not hold a database connection.
            List<SettlementCredit> credits = fetchWithinTimeout(source, escrow, period);
            return reconciliationService.reconcilePulled(escrow, period, credits, source.amountBasis());
        } catch (RuntimeException e) {
            log.error("Settlement pull failed: escrow={} period={}", escrow.getCode(), period, e);
            return reconciliationService.recordFailedPull(escrow, period, startedAt,
                    e.getMessage() == null ? e.getClass().getName() : e.getMessage());
        }
    }

    /**
     * The fetch, abandoned when the bank has not answered in time.
     *
     * <p>The contract asks a source to bound its own calls, and this does not rely on it: a source
     * that waits for ever holds the schedule for ever, and every later night goes unpulled without
     * anything failing. The fetch runs on a thread of its own, which is interrupted on timeout.
     */
    private List<SettlementCredit> fetchWithinTimeout(SettlementSource source, EscrowAccount escrow, LocalDate period) {
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<List<SettlementCredit>> fetch = executor.submit(() -> source.fetch(escrow, period));
            try {
                return fetch.get(fetchTimeout.toSeconds(), TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                fetch.cancel(true);
                // Not waited for: a source that ignores the interrupt would hold this pull as it
                // held the fetch. Its thread is left to finish or not on its own.
                executor.shutdownNow();
                throw new IllegalStateException("the bank did not answer within "
                        + fetchTimeout.toSeconds() + " seconds");
            } catch (ExecutionException e) {
                if (e.getCause() instanceof RuntimeException failure) {
                    throw failure;
                }
                throw new IllegalStateException("settlement fetch failed", e.getCause());
            } catch (InterruptedException e) {
                fetch.cancel(true);
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while fetching the settlement list", e);
            }
        }
    }
}
