package com.artivisi.paymentgateway.service;

import com.artivisi.paymentgateway.dto.SettlementCredit;
import com.artivisi.paymentgateway.exception.InvalidRequestException;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Parses an imported settlement statement into {@link SettlementCredit}s. Format (header row +
 * data): {@code vaNumber,bankReference,amount,transactionTime}, transactionTime ISO-8601 instant.
 * Fails loud on malformed rows.
 *
 * <p>The reference column may carry either reference a bank identifies the payment by: the one from
 * the payment callback (the transaction id, under whatever name the bank gives it) or its core-banking journal number, which is
 * what a transaction-portal export carries instead. Reconciliation tries both, so the column needs
 * no per-file declaration. The <em>amount</em> column does — see
 * {@link com.artivisi.paymentgateway.dto.SettlementAmountBasis}.
 */
@Component
public class SettlementCsvParser {

    /** The layout's one header line. A file that does not begin with it is not this layout. */
    static final String HEADER = "vaNumber,bankReference,amount,transactionTime";
    private static final int COLUMNS = 4;

    public List<SettlementCredit> parse(InputStream input) {
        List<SettlementCredit> credits = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String line;
            boolean header = true;
            int lineNumber = 0;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                if (line.isBlank()) {
                    continue;
                }
                if (header) {
                    // Read, not skipped. The first line used to be discarded whatever it held, so a
                    // file exported without its header lost its first credit without a word.
                    requireHeader(line);
                    header = false;
                    continue;
                }
                String[] fields = line.split(",", -1);
                if (fields.length != COLUMNS) {
                    throw new InvalidRequestException("settlement row " + lineNumber + " must have exactly "
                            + COLUMNS + " columns (" + HEADER + ") but has " + fields.length + ": " + line);
                }
                try {
                    credits.add(new SettlementCredit(fields[0].trim(), fields[1].trim(),
                            new BigDecimal(fields[2].trim()), Instant.parse(fields[3].trim())));
                } catch (RuntimeException e) {
                    throw new InvalidRequestException(
                            "settlement row " + lineNumber + " is invalid: " + line + " (" + e.getMessage() + ")");
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("failed to read settlement statement", e);
        }
        return credits;
    }

    private static void requireHeader(String firstLine) {
        // Spreadsheets save UTF-8 CSV behind a byte-order mark; it is not part of the header.
        String candidate = firstLine.startsWith("\uFEFF") ? firstLine.substring(1) : firstLine;
        String normalised = String.join(",", java.util.Arrays.stream(candidate.split(",", -1))
                .map(String::trim).toList());
        if (!HEADER.equals(normalised)) {
            throw new InvalidRequestException("settlement file must begin with the header line " + HEADER
                    + " but begins with: " + firstLine);
        }
    }
}
