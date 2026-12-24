package com.artivisi.paymentgateway.service;

import com.artivisi.paymentgateway.dto.SettlementCredit;
import com.artivisi.paymentgateway.exception.InvalidRequestException;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The settlement file is read strictly: a row the parser cannot place is a refusal, never a skip. */
class SettlementCsvParserTest {

    private static final String HEADER = "vaNumber,bankReference,amount,transactionTime";
    private static final String ROW_1 = "9300000001,REF-1,100000,2026-06-25T03:00:00Z";
    private static final String ROW_2 = "9300000002,REF-2,250000,2026-06-25T04:00:00Z";

    private final SettlementCsvParser parser = new SettlementCsvParser();

    private List<SettlementCredit> parse(String content) {
        return parser.parse(new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void readsEveryRowUnderTheHeader() {
        assertThat(parse(HEADER + "\n" + ROW_1 + "\n\n" + ROW_2 + "\n")).containsExactly(
                new SettlementCredit("9300000001", "REF-1", new BigDecimal("100000"), Instant.parse("2026-06-25T03:00:00Z")),
                new SettlementCredit("9300000002", "REF-2", new BigDecimal("250000"), Instant.parse("2026-06-25T04:00:00Z")));
    }

    @Test
    void acceptsAHeaderBehindAByteOrderMark_asSpreadsheetsWriteIt() {
        assertThat(parse("\uFEFF" + HEADER + "\r\n" + ROW_1 + "\r\n")).hasSize(1);
    }

    /**
     * The first line used to be discarded unread. A file exported without its header then lost its
     * first credit in silence: a recorded payment was reported as never settled, or an unrecorded
     * one was never recovered.
     */
    @Test
    void aFileWithoutTheHeader_isRefused_notReadFromItsSecondRow() {
        assertThatThrownBy(() -> parse(ROW_1 + "\n" + ROW_2 + "\n"))
                .isInstanceOf(InvalidRequestException.class)
                .hasMessageContaining(HEADER);
    }

    @Test
    void aRowWithMoreColumnsThanTheLayout_isRefused() {
        assertThatThrownBy(() -> parse(HEADER + "\n" + ROW_1 + ",extra\n"))
                .isInstanceOf(InvalidRequestException.class)
                .hasMessageContaining("row 2");
    }

    @Test
    void aRowWithFewerColumns_isRefused() {
        assertThatThrownBy(() -> parse(HEADER + "\n9300000001,REF-1,100000\n"))
                .isInstanceOf(InvalidRequestException.class)
                .hasMessageContaining("row 2");
    }
}
