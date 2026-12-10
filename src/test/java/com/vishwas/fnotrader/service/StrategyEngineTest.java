package com.vishwas.fnotrader.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.vishwas.fnotrader.model.Models.Candle;
import com.vishwas.fnotrader.model.Models.IntradaySeries;
import com.vishwas.fnotrader.model.Models.PreOpenRow;
import com.vishwas.fnotrader.model.Models.TradeSetup;

class StrategyEngineTest {

    private final StrategyEngine engine =
            new StrategyEngine(new StrategyEngine.Params(0.30, 0.25, 1, LocalTime.of(15, 15)));

    private static PreOpenRow pre(double prev, double iep) {
        return new PreOpenRow("TEST", prev, iep, iep - prev, (iep - prev) / prev * 100, 1000, 1e6, 1e9, 0, 0, 100, 50, 33, "");
    }

    private static Candle c(String time, double open, double close) {
        return new Candle(time, open, Math.max(open, close), Math.min(open, close), close);
    }

    @Test
    void entersAt0916WhenFirstCandleFollowsGapAndExitsOnFirstRedCandle() {
        List<Candle> candles = List.of(c("09:15", 100, 100.6), c("09:16", 100.6, 101.2), c("09:17", 101.2, 101.8),
                c("09:18", 101.8, 101.5));
        TradeSetup t = engine.evaluate(pre(99, 100.2), 1, candles, candles.size());
        assertEquals("09:16", t.slot());
        assertEquals("BUY", t.side());
        assertEquals(100.6, t.entryPrice());
        assertEquals("REVERSAL", t.exitReason());
        assertEquals(101.5, t.exitPrice());
        assertEquals(0.89, t.pnlPct());
    }

    @Test
    void shortSideStopsOutWhenPriceRisesThroughFirstCandleHigh() {
        List<Candle> candles = List.of(c("09:15", 100, 99.4), c("09:16", 99.4, 99.2), c("09:17", 99.2, 100.3));
        TradeSetup t = engine.evaluate(pre(101, 99.8), 1, candles, candles.size());
        assertEquals("SELL", t.side());
        assertEquals("STOP_LOSS", t.exitReason());
        assertTrue(t.pnlPct() < 0);
    }

    @Test
    void fallsBackTo0920WhenFirstCandleOpposesBiasButBlockConfirms() {
        List<Candle> candles = new ArrayList<>(List.of(c("09:15", 100, 99.8), c("09:16", 99.8, 100.1),
                c("09:17", 100.1, 100.4), c("09:18", 100.4, 100.7), c("09:19", 100.7, 101.0)));
        TradeSetup t = engine.evaluate(pre(99, 100.2), 1, candles, 5);
        assertEquals("09:20", t.slot());
        assertEquals("BUY", t.side());
        assertEquals(101.0, t.entryPrice());
        assertEquals("OPEN", t.exitReason());
    }

    @Test
    void emaExitHoldsThroughASingleRedCandleAndExitsWhenCloseFallsBelowTheEma() {
        List<Candle> candles = List.of(c("09:15", 100, 100.6), c("09:16", 100.6, 101.2), c("09:17", 101.2, 101.8),
                c("09:18", 101.8, 101.3), c("09:19", 101.3, 100.4));
        TradeSetup reversal = engine.evaluate(pre(99, 100.2), 1, candles, candles.size());
        assertEquals("REVERSAL", reversal.exitReason());
        assertEquals("09:19", reversal.exitTime());

        StrategyEngine emaEngine = new StrategyEngine(new StrategyEngine.Params(0.30, 0.25, 1, LocalTime.of(15, 15),
                new StrategyEngine.ExitSpec("EMA", 9, 1)));
        TradeSetup ema = emaEngine.evaluate(pre(99, 100.2), 1, candles, candles.size());
        assertEquals("EMA_EXIT", ema.exitReason());
        assertEquals("09:20", ema.exitTime());
        assertEquals(100.4, ema.exitPrice());
    }

    @Test
    void fiveMinuteEmaIsOnlyDefinedWhenAFiveMinuteCandleCompletes() {
        List<Candle> candles = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            candles.add(c(LocalTime.of(9, 15 + i).toString(), 100 + i, 101 + i));
        }
        double[] ema = Ema.series(candles, 9, 5);
        assertTrue(Double.isNaN(ema[3]));
        assertEquals(105.0, ema[4]);
        assertTrue(Double.isNaN(ema[8]));
        assertEquals(0.2 * 110 + 0.8 * 105.0, ema[9], 1e-9);
    }

    @Test
    void noTradeWhenGapTooSmallOrCandleStillForming() {
        List<Candle> candles = List.of(c("09:15", 100, 100.5));
        assertEquals("NO_TRADE", engine.evaluate(pre(100, 100.05), 0, candles, 1).status());
        assertEquals("WAITING", engine.evaluate(pre(99, 100.2), 1, candles, 0).status());
        assertNull(engine.evaluate(pre(100, 100.05), 0, candles, 1).entryPrice());
    }

    @Test
    void candlesAreBuiltFromMinutePrintsAndGapsAreFilled() {
        LocalDate d = LocalDate.of(2026, 12, 10);
        long base = d.atTime(9, 15, 2).toEpochSecond(java.time.ZoneOffset.UTC) * 1000;
        long[] ts = {base, base + 57_000, base + 3 * 60_000 + 57_000};
        double[] prices = {100, 101, 99};
        IntradaySeries s = new IntradaySeries(d, "TEST", null, 0, ts, prices, "NNN");
        List<Candle> out = CandleBuilder.build(s);
        assertEquals(4, out.size());
        assertEquals("09:15", out.get(0).time());
        assertEquals(101, out.get(0).close());
        assertEquals(101, out.get(1).close());
        assertEquals(99, out.get(3).close());
        assertEquals(101, out.get(3).open());
    }
}
