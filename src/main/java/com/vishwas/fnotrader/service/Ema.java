package com.vishwas.fnotrader.service;

import java.time.LocalTime;
import java.util.Arrays;
import java.util.List;

import com.vishwas.fnotrader.model.Models.Candle;

/** Exponential moving average over 1-minute candles, optionally on 5-minute candles aligned to 09:15. */
public final class Ema {

    private static final int SESSION_START_MINUTE = 9 * 60 + 15;

    private Ema() {
    }

    /**
     * EMA value at the end of every completed {@code tf}-minute candle (NaN elsewhere). The EMA is seeded with the
     * first candle's close, so the first few values are less reliable on a short morning history.
     * With {@code tf} = 5 the value at 1-minute index j is the EMA of the 5-minute closes up to the block ending at j.
     */
    public static double[] series(List<Candle> candles, int period, int tf) {
        double[] out = new double[candles.size()];
        Arrays.fill(out, Double.NaN);
        double alpha = 2.0 / (period + 1);
        double ema = Double.NaN;
        for (int j = 0; j < candles.size(); j++) {
            LocalTime start = Candle.start(candles.get(j));
            int offset = start.getHour() * 60 + start.getMinute() - SESSION_START_MINUTE;
            boolean completes = tf <= 1 || Math.floorMod(offset, tf) == tf - 1;
            if (completes) {
                double close = candles.get(j).close();
                ema = Double.isNaN(ema) ? close : alpha * close + (1 - alpha) * ema;
                out[j] = ema;
            }
        }
        return out;
    }
}
