package com.vishwas.fnotrader.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.vishwas.fnotrader.store.HistoryDb.DailyBar;

class OptionAndHistoryTest {

    @Test
    void atTheMoneyCallAndPutFollowPutCallParityAndDelta() {
        double call = OptionModel.price(true, 1000, 1000, 20 / 365.0, 0.30, 0.07);
        double put = OptionModel.price(false, 1000, 1000, 20 / 365.0, 0.30, 0.07);
        assertTrue(call > 25 && call < 35, "ATM call premium was " + call);
        assertTrue(Math.abs(call - put) < 10, "call and put should be close at the money");
        double delta = OptionModel.delta(true, 1000, 1000, 20 / 365.0, 0.30, 0.07);
        assertTrue(delta > 0.45 && delta < 0.60);
        assertTrue(OptionModel.price(true, 1020, 1000, 20 / 365.0, 0.30, 0.07) > call);
    }

    @Test
    void expiryIsLastTuesdayAndRollsOver() {
        assertEquals(LocalDate.of(2026, 12, 29), OptionModel.nextExpiry(LocalDate.of(2026, 12, 10)));
        assertEquals(LocalDate.of(2027, 1, 26), OptionModel.nextExpiry(LocalDate.of(2026, 12, 30)));
    }

    @Test
    void gapContinuationStatsIgnoreCorporateActionGaps() {
        List<DailyBar> bars = List.of(
                new DailyBar(LocalDate.of(2026, 1, 1), "X", 100, 101, 103, 100, 102, 1, 1, 1),   // gap up, continued
                new DailyBar(LocalDate.of(2026, 1, 2), "X", 100, 101, 102, 99, 99.5, 1, 1, 1),   // gap up, faded
                new DailyBar(LocalDate.of(2026, 1, 3), "X", 100, 40, 41, 39, 41, 1, 1, 1));      // split: ignored
        PredictionService.DirStats up = PredictionService.stats(bars, 1, 0.3, Double.MAX_VALUE);
        assertEquals(2, up.days());
        assertEquals(50.0, up.continuePct());
    }

    @Test
    void bhavcopyRowsAreFilteredToFnoEquity() {
        String csv = "SYMBOL, SERIES, DATE1, PREV_CLOSE, OPEN_PRICE, HIGH_PRICE, LOW_PRICE, LAST_PRICE, CLOSE_PRICE, AVG_PRICE, TTL_TRD_QNTY, TURNOVER_LACS, NO_OF_TRADES, DELIV_QTY, DELIV_PER\n"
                + "SBIN, EQ, 10-Dec-2026, 800.00, 805.00, 812.00, 798.00, 810.00, 809.50, 805.00, 1000, 80.5, 10, 500, 50.00\n"
                + "SBIN, BE, 10-Dec-2026, 800.00, 805.00, 812.00, 798.00, 810.00, 809.50, 805.00, 1000, 80.5, 10, -, -\n"
                + "OTHER, EQ, 10-Dec-2026, 10, 10, 10, 10, 10, 10, 10, 1, 1, 1, 1, 1\n";
        List<DailyBar> out = BackfillService.parse(csv, Set.of("SBIN"));
        assertEquals(1, out.size());
        assertEquals(809.5, out.get(0).close());
        assertEquals(50.0, out.get(0).delivPct());
    }
}
