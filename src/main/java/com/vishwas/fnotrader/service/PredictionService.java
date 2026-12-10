package com.vishwas.fnotrader.service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import com.vishwas.fnotrader.config.NseProperties;
import com.vishwas.fnotrader.store.HistoryDb;
import com.vishwas.fnotrader.store.HistoryDb.DailyBar;

/**
 * Statistical (rule-based, no AI) prediction from the stored history: when a stock opens with a gap in one
 * direction, how often does the day continue that way? The stock's own record is blended with the record of all
 * F&amp;O stocks that gapped by a similar size, weighted by how many days the stock itself has.
 */
@Service
public class PredictionService {

    public record DirStats(String direction, int days, double continuePct, double heldGapPct, double avgMovePct,
                           double avgGapPct) {
    }

    public record Prediction(String symbol, double gapPct, String side, String bucket, int sampleDays,
                             double stockContinuePct, double marketContinuePct, double probPct, double heldGapPct,
                             double avgMovePct, double avgRangePct, double avgDelivPct, String confidence,
                             int realDays, Double realSustainPct, String summary) {
    }

    public record Study(String symbol, Prediction prediction, DirStats up, DirStats down, List<DailyBar> recent,
                        int totalDays, double avgRangePct, double avgDelivPct) {
    }

    private static final double[] EDGES = {0.3, 0.75, 1.5, 3.0, 20.0};
    private static final int BLEND_WEIGHT = 15;
    private static final double MAX_GAP = 20.0;

    private final HistoryDb db;
    private final NseProperties props;
    private volatile String cacheStamp = "";
    private volatile Map<String, List<DailyBar>> cache = Map.of();
    private final Map<String, DirStats> poolCache = new HashMap<>();

    public PredictionService(HistoryDb db, NseProperties props) {
        this.db = db;
        this.props = props;
    }

    private synchronized Map<String, List<DailyBar>> bars() {
        String stamp = db.barStamp();
        if (!stamp.equals(cacheStamp)) {
            cache = db.loadBars();
            poolCache.clear();
            cacheStamp = stamp;
        }
        return cache;
    }

    public boolean hasHistory() {
        return !bars().isEmpty();
    }

    private static double gap(DailyBar b) {
        return b.prevClose() > 0 ? (b.open() / b.prevClose() - 1) * 100 : 0;
    }

    /** Statistics for days where the stock gapped in direction {@code dir} by [lo, hi) percent. */
    static DirStats stats(List<DailyBar> list, int dir, double lo, double hi) {
        int n = 0;
        int cont = 0;
        int held = 0;
        double move = 0;
        double gapSum = 0;
        for (DailyBar b : list) {
            if (b.open() <= 0 || b.prevClose() <= 0) {
                continue;
            }
            double g = gap(b);
            double mag = dir * g;
            if (Math.abs(g) > MAX_GAP || mag < lo || mag >= hi) {
                continue;
            }
            n++;
            if ((b.close() - b.open()) * dir > 0) cont++;
            if ((b.close() - b.prevClose()) * dir > 0) held++;
            move += (b.close() / b.open() - 1) * 100 * dir;
            gapSum += g;
        }
        String name = dir > 0 ? "GAP_UP" : "GAP_DOWN";
        return n == 0 ? new DirStats(name, 0, 0, 0, 0, 0)
                : new DirStats(name, n, round(cont * 100.0 / n), round(held * 100.0 / n), round(move / n), round(gapSum / n));
    }

    private DirStats pool(int dir, double lo, double hi, LocalDate asOf) {
        String key = dir + "|" + lo + "|" + asOf;
        synchronized (poolCache) {
            DirStats cached = poolCache.get(key);
            if (cached != null) {
                return cached;
            }
        }
        List<DailyBar> all = new ArrayList<>();
        bars().values().forEach(l -> all.addAll(before(l, asOf)));
        DirStats s = stats(all, dir, lo, hi);
        synchronized (poolCache) {
            poolCache.put(key, s);
        }
        return s;
    }

    /** Bars strictly before {@code asOf}, so a day's own result never leaks into its prediction. */
    private static List<DailyBar> before(List<DailyBar> list, LocalDate asOf) {
        return list.stream().filter(b -> b.date().isBefore(asOf)).toList();
    }

    private LocalDate tomorrow() {
        return LocalDate.now(props.zoneId()).plusDays(1);
    }

    public Prediction predict(String symbol, double gapPct) {
        return predict(symbol, gapPct, tomorrow());
    }

    /** Prediction using only history from days before {@code asOf}. */
    public Prediction predict(String symbol, double gapPct, LocalDate asOf) {
        List<DailyBar> list = before(bars().getOrDefault(symbol, List.of()), asOf);
        int dir = gapPct >= props.minGapPct() ? 1 : gapPct <= -props.minGapPct() ? -1 : 0;
        int[] real = db.realSustain(symbol, asOf);
        Double realPct = real[0] == 0 ? null : round(real[1] * 100.0 / real[0]);
        int tail = Math.min(30, list.size());
        double range = 0;
        double deliv = 0;
        for (DailyBar b : list.subList(list.size() - tail, list.size())) {
            range += b.open() > 0 ? (b.high() - b.low()) / b.open() * 100 : 0;
            deliv += b.delivPct();
        }
        range = tail == 0 ? 0 : round(range / tail);
        deliv = tail == 0 ? 0 : round(deliv / tail);
        if (dir == 0) {
            return new Prediction(symbol, gapPct, "NONE", "-", 0, 0, 0, 50, 0, 0, range, deliv, "-", real[0], realPct,
                    "Pre-open gap is below " + props.minGapPct() + "% - no directional edge.");
        }
        double mag = Math.abs(gapPct);
        int b = 0;
        while (b < EDGES.length - 2 && mag >= EDGES[b + 1]) {
            b++;
        }
        DirStats own = stats(list, dir, EDGES[0], Double.MAX_VALUE);
        DirStats market = pool(dir, EDGES[b], EDGES[b + 1], asOf);
        double mp = market.days() == 0 ? 50 : market.continuePct();
        double prob = (own.days() * (own.days() == 0 ? 0 : own.continuePct()) + BLEND_WEIGHT * mp) / (own.days() + BLEND_WEIGHT);
        double move = own.days() >= 5 ? own.avgMovePct() : market.avgMovePct();
        String conf = own.days() >= 20 ? "HIGH" : own.days() >= 8 ? "MEDIUM" : "LOW";
        String side = dir > 0 ? "LONG" : "SHORT";
        String bucket = EDGES[b] + "-" + EDGES[b + 1] + "%";
        String text = (dir > 0 ? "Gap-ups" : "Gap-downs") + " in " + symbol + ": " + own.days() + " days, continued the same way "
                + own.continuePct() + "%; all F&O stocks with a " + bucket + " gap: " + market.days() + " days, "
                + market.continuePct() + "%. Blended probability " + round(prob) + "%.";
        return new Prediction(symbol, round(gapPct), side, bucket, own.days(), own.continuePct(), market.continuePct(),
                round(prob), own.heldGapPct(), move, range, deliv, conf, real[0], realPct, text);
    }

    public Study study(String symbol, Double gapPct) {
        List<DailyBar> list = bars().getOrDefault(symbol, List.of());
        double gap = gapPct == null ? 0 : gapPct;
        Prediction p = predict(symbol, gap);
        int from = Math.max(0, list.size() - 30);
        List<DailyBar> recent = new ArrayList<>(list.subList(from, list.size()));
        java.util.Collections.reverse(recent);
        return new Study(symbol, p, stats(list, 1, props.minGapPct(), Double.MAX_VALUE),
                stats(list, -1, props.minGapPct(), Double.MAX_VALUE), recent, list.size(), p.avgRangePct(), p.avgDelivPct());
    }

    /** Volatility from the last 30 daily closes before {@code asOf} (annualised), used as the implied-volatility estimate. */
    public double annualVolatility(String symbol) {
        return annualVolatility(symbol, tomorrow());
    }

    public double annualVolatility(String symbol, LocalDate asOf) {
        List<DailyBar> list = before(bars().getOrDefault(symbol, List.of()), asOf);
        int n = Math.min(31, list.size());
        if (n < 11) {
            return props.ivDefault();
        }
        List<DailyBar> t = list.subList(list.size() - n, list.size());
        double sum = 0;
        double sq = 0;
        int k = 0;
        for (int i = 1; i < t.size(); i++) {
            if (t.get(i - 1).close() <= 0 || t.get(i).close() <= 0) {
                continue;
            }
            double r = Math.log(t.get(i).close() / t.get(i - 1).close());
            sum += r;
            sq += r * r;
            k++;
        }
        if (k < 10) {
            return props.ivDefault();
        }
        double mean = sum / k;
        double sd = Math.sqrt(Math.max(0, sq / k - mean * mean));
        return Math.min(0.8, Math.max(0.15, sd * Math.sqrt(252)));
    }

    private static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
