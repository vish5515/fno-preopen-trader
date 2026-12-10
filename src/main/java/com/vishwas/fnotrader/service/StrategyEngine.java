package com.vishwas.fnotrader.service;

import java.time.LocalTime;
import java.util.List;

import com.vishwas.fnotrader.model.Models.Candle;
import com.vishwas.fnotrader.model.Models.PreOpenRow;
import com.vishwas.fnotrader.model.Models.TradeSetup;

/**
 * Opening-candle strategy.
 * <ul>
 * <li>Bias comes from the pre-open gap (IEP vs previous close): gap up = LONG, gap down = SHORT.</li>
 * <li>09:16 entry: the first 1-minute candle (09:15) closes in the bias direction - enter at its close.</li>
 * <li>09:20 entry (only if 09:16 was missed): the 09:15-09:19 block must agree with the bias, price must hold
 * on the right side of the pre-open IEP and close in the top (LONG) / bottom (SHORT) 35% of the block range.</li>
 * <li>Stop = extreme of the entry block (never tighter than minStopPct). Exit = first candle(s) closing against
 * the position (reversal), the stop, or the square-off time.</li>
 * </ul>
 */
public final class StrategyEngine {

    /** How a trade is exited: the first reversal candle, or a candle closing beyond an EMA of the given period/timeframe. */
    public record ExitSpec(String mode, int period, int tf) {

        public static final ExitSpec REVERSAL = new ExitSpec("REVERSAL", 0, 1);

        public boolean isEma() {
            return "EMA".equals(mode);
        }

        public String label() {
            return isEma() ? "EMA " + period + " (" + tf + "-min)" : "First reversal candle";
        }

        public static ExitSpec of(String mode, Integer period, Integer tf, ExitSpec fallback) {
            if (mode == null || mode.isBlank()) {
                return fallback;
            }
            if (!"EMA".equalsIgnoreCase(mode)) {
                return REVERSAL;
            }
            int p = period == null ? (fallback.isEma() ? fallback.period() : 9) : period;
            int t = tf == null ? (fallback.isEma() ? fallback.tf() : 1) : tf;
            if (p < 2 || p > 200 || (t != 1 && t != 5)) {
                throw new IllegalArgumentException("EMA period must be 2-200 and timeframe 1 or 5 minutes");
            }
            return new ExitSpec("EMA", p, t);
        }
    }

    public record Params(double minGapPct, double minStopPct, int reversalCandles, LocalTime squareOff, ExitSpec exit) {

        public Params(double minGapPct, double minStopPct, int reversalCandles, LocalTime squareOff) {
            this(minGapPct, minStopPct, reversalCandles, squareOff, ExitSpec.REVERSAL);
        }
    }

    private static final String LONG = "LONG";
    private static final String SHORT = "SHORT";

    private final Params params;

    public StrategyEngine(Params params) {
        this.params = params;
    }

    /**
     * @param complete number of leading candles that are fully formed (all candles for historical days)
     */
    public TradeSetup evaluate(PreOpenRow pre, int rank, List<Candle> candles, int complete) {
        String bias = pre.pChange() >= params.minGapPct() ? LONG : pre.pChange() <= -params.minGapPct() ? SHORT : "NEUTRAL";
        Candle first = candles.isEmpty() ? null : candles.get(0);
        String dir = first == null ? null : Candle.green(first) ? "GREEN" : Candle.red(first) ? "RED" : "DOJI";
        Builder b = new Builder(pre, rank, bias, first, dir);

        if (first == null || !"09:15".equals(first.time())) {
            return b.none("WAITING", "No 09:15 candle yet");
        }
        if (complete < 1) {
            return b.none("WAITING", "First 1-minute candle is still forming");
        }
        if ("NEUTRAL".equals(bias)) {
            return b.none("NO_TRADE", "Pre-open gap below " + params.minGapPct() + "% - no directional bias");
        }
        boolean isLong = LONG.equals(bias);

        if (isLong ? Candle.green(first) : Candle.red(first)) {
            return enter(b, candles, complete, "09:16", 1, first.close(), isLong ? first.low() : first.high(), isLong);
        }
        if (complete < 5) {
            return b.none("WAITING", "First candle opposes the bias; waiting for the 09:20 confirmation");
        }
        return confirmAt0920(b, candles, complete, pre, isLong);
    }

    private TradeSetup confirmAt0920(Builder b, List<Candle> c, int complete, PreOpenRow pre, boolean isLong) {
        double high = -Double.MAX_VALUE;
        double low = Double.MAX_VALUE;
        for (int i = 0; i < 5; i++) {
            high = Math.max(high, c.get(i).high());
            low = Math.min(low, c.get(i).low());
        }
        double open = c.get(0).open();
        double close = c.get(4).close();
        double position = high == low ? 0.5 : (close - low) / (high - low);
        StringBuilder why = new StringBuilder();
        if (isLong) {
            if (close <= open) why.append("09:15-09:19 block is not green; ");
            if (close < pre.iep()) why.append("price below pre-open IEP; ");
            if (position < 0.65) why.append("close not in top 35% of range; ");
            if (close <= c.get(3).close()) why.append("last candle not rising; ");
        } else {
            if (close >= open) why.append("09:15-09:19 block is not red; ");
            if (close > pre.iep()) why.append("price above pre-open IEP; ");
            if (position > 0.35) why.append("close not in bottom 35% of range; ");
            if (close >= c.get(3).close()) why.append("last candle not falling; ");
        }
        if (why.length() > 0) {
            return b.none("NO_TRADE", "09:20 confirmation failed: " + why.toString().trim());
        }
        return enter(b, c, complete, "09:20", 5, close, isLong ? low : high, isLong);
    }

    private TradeSetup enter(Builder b, List<Candle> candles, int complete, String slot, int nextIdx,
                             double entry, double rawStop, boolean isLong) {
        double minGap = entry * params.minStopPct() / 100.0;
        double stop = isLong ? Math.min(rawStop, entry - minGap) : Math.max(rawStop, entry + minGap);
        double riskPct = Math.abs(entry - stop) / entry * 100.0;
        String side = isLong ? "BUY" : "SELL";

        String exitTime = null;
        Double exitPrice = entry;
        String exitReason = "OPEN";
        double runUp = 0;
        double drawdown = 0;
        int held = 0;
        int opposite = 0;
        double[] ema = params.exit().isEma() ? Ema.series(candles, params.exit().period(), params.exit().tf()) : null;
        for (int i = nextIdx; i < complete && i < candles.size(); i++) {
            Candle c = candles.get(i);
            held++;
            double favourable = isLong ? c.high() - entry : entry - c.low();
            double adverse = isLong ? entry - c.low() : c.high() - entry;
            runUp = Math.max(runUp, favourable / entry * 100.0);
            drawdown = Math.max(drawdown, adverse / entry * 100.0);
            String endLabel = Candle.start(c).plusMinutes(1).toString();
            if (isLong ? c.low() <= stop : c.high() >= stop) {
                exitPrice = isLong ? Math.min(stop, c.open()) : Math.max(stop, c.open());
                exitReason = "STOP_LOSS";
                exitTime = endLabel;
                break;
            }
            if (ema != null) {
                if (!Double.isNaN(ema[i]) && (isLong ? c.close() < ema[i] : c.close() > ema[i])) {
                    exitPrice = c.close();
                    exitReason = "EMA_EXIT";
                    exitTime = endLabel;
                    break;
                }
            } else {
                boolean against = isLong ? Candle.red(c) : Candle.green(c);
                opposite = against ? opposite + 1 : 0;
                if (opposite >= params.reversalCandles()) {
                    exitPrice = c.close();
                    exitReason = "REVERSAL";
                    exitTime = endLabel;
                    break;
                }
            }
            if (!Candle.start(c).plusMinutes(1).isBefore(params.squareOff())) {
                exitPrice = c.close();
                exitReason = "SQUARE_OFF";
                exitTime = endLabel;
                break;
            }
            exitPrice = c.close();
        }
        double pnl = (isLong ? exitPrice - entry : entry - exitPrice) / entry * 100.0;
        return new TradeSetup(b.pre.symbol(), b.rank, b.bias, b.pre.pChange(), b.pre.iep(), b.pre.prevClose(),
                b.pre.imbalancePct(), slot, "TRIGGERED", "Entered at " + slot, side, slot, round(entry),
                round(stop), round(riskPct), exitTime, round(exitPrice), exitReason, round(pnl), round(runUp),
                round(drawdown), held, b.first, b.dir);
    }

    private static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static final class Builder {
        final PreOpenRow pre;
        final int rank;
        final String bias;
        final Candle first;
        final String dir;

        Builder(PreOpenRow pre, int rank, String bias, Candle first, String dir) {
            this.pre = pre;
            this.rank = rank;
            this.bias = bias;
            this.first = first;
            this.dir = dir;
        }

        TradeSetup none(String status, String reason) {
            return new TradeSetup(pre.symbol(), rank, bias, pre.pChange(), pre.iep(), pre.prevClose(),
                    pre.imbalancePct(), "NONE", status, reason, null, null, null, null, null, null, null, null,
                    null, null, null, null, first, dir);
        }
    }
}
