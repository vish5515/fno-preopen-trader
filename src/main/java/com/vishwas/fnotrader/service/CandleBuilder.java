package com.vishwas.fnotrader.service;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

import com.vishwas.fnotrader.model.Models.Candle;
import com.vishwas.fnotrader.model.Models.IntradayPoint;
import com.vishwas.fnotrader.model.Models.IntradaySeries;

/**
 * Builds 1-minute candles from NSE's intraday series (one price roughly every minute, stamped :59).
 * The open of a candle is the previous candle's close (first candle: first normal-session print); high/low are
 * taken from the prices seen inside the minute, so they are exact only when NSE published several prints.
 */
public final class CandleBuilder {

    private static final LocalTime SESSION_START = LocalTime.of(9, 15);
    private static final LocalTime SESSION_END = LocalTime.of(15, 30);

    private CandleBuilder() {
    }

    public static List<Candle> build(IntradaySeries series) {
        TreeMap<LocalTime, List<Double>> byMinute = new TreeMap<>();
        for (IntradayPoint p : series.toPoints()) {
            LocalTime t = p.time().toLocalTime();
            if (p.phase() != 'N' || t.isBefore(SESSION_START) || !t.isBefore(SESSION_END)) {
                continue;
            }
            byMinute.computeIfAbsent(t.withSecond(0).withNano(0), k -> new ArrayList<>()).add(p.price());
        }
        List<Candle> out = new ArrayList<>();
        if (byMinute.isEmpty()) {
            return out;
        }
        double prevClose = byMinute.firstEntry().getValue().get(0);
        LocalTime last = byMinute.lastKey();
        for (LocalTime t = byMinute.firstKey(); !t.isAfter(last); t = t.plusMinutes(1)) {
            List<Double> prices = byMinute.get(t);
            double open = prevClose;
            double high = open;
            double low = open;
            double close = open;
            if (prices != null) {
                for (double p : prices) {
                    high = Math.max(high, p);
                    low = Math.min(low, p);
                }
                close = prices.get(prices.size() - 1);
            }
            out.add(new Candle(t.toString(), open, high, low, close));
            prevClose = close;
        }
        return out;
    }
}
