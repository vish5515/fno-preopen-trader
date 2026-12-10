package com.vishwas.fnotrader.service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import org.springframework.stereotype.Service;

import com.vishwas.fnotrader.config.NseProperties;
import com.vishwas.fnotrader.model.Models.Candle;
import com.vishwas.fnotrader.model.Models.IntradayPoint;
import com.vishwas.fnotrader.model.Models.IntradaySeries;
import com.vishwas.fnotrader.model.Models.MoverSnapshot;
import com.vishwas.fnotrader.model.Models.PreOpenRow;
import com.vishwas.fnotrader.model.Models.PreOpenSnapshot;
import com.vishwas.fnotrader.model.Models.TradeSetup;
import com.vishwas.fnotrader.model.Models.Verdict;
import com.vishwas.fnotrader.store.DataStore;
import com.vishwas.fnotrader.store.SymbolFiles;

/** Reads stored data and derives candles, trade setups and the "stayed high / stayed low" verdicts. */
@Service
public class AnalysisService {

    public record SetupStats(int evaluated, int triggered, int at0916, int at0920, int wins, int losses, int open,
                             double winRatePct, double avgPnlPct, double totalPnlPct) {
    }

    public record SetupReport(String date, List<TradeSetup> setups, SetupStats stats) {
    }

    public record AnalysisReport(String date, Map<String, Integer> counts, double gainersStayedHighPct,
                                 double losersStayedLowPct, List<Verdict> rows) {
    }

    public record LeaderRow(String symbol, int days, int gainerDays, int stayedHighDays, int loserDays,
                            int stayedLowDays, int trades, int wins, double avgTradePnlPct, double sustainScore) {
    }

    public record StockDetail(String date, String symbol, PreOpenRow preOpen, List<IntradayPoint> points,
                              List<Candle> candles, TradeSetup setup) {
    }

    private final DataStore store;
    private final NseProperties props;

    public AnalysisService(DataStore store, NseProperties props) {
        this.store = store;
        this.props = props;
    }

    // ------------------------------------------------------------------ stored data access

    public Optional<LocalDate> latestDate() {
        return store.dates().stream().filter(d -> store.exists(d, "preopen.json")).findFirst();
    }

    public LocalDate resolve(String date) {
        if (date != null && !date.isBlank()) {
            return LocalDate.parse(date);
        }
        return latestDate().orElse(LocalDate.now(props.zoneId()));
    }

    public Optional<PreOpenSnapshot> preOpen(LocalDate date) {
        return store.readJson(date, "preopen.json", PreOpenSnapshot.class);
    }

    public Map<String, MoverSnapshot> movers(LocalDate date) {
        Map<String, MoverSnapshot> out = new LinkedHashMap<>();
        for (String slot : CaptureService.SLOTS) {
            store.readJson(date, "movers-" + slot + ".json", MoverSnapshot.class).ifPresent(m -> out.put(slot, m));
        }
        return out;
    }

    public Optional<IntradaySeries> series(LocalDate date, String symbol) {
        return store.readJson(date, "intraday/" + SymbolFiles.encode(symbol) + ".json", IntradaySeries.class);
    }

    public List<String> storedMoverSlots(LocalDate date) {
        return new ArrayList<>(movers(date).keySet());
    }

    public int intradayCount(LocalDate date) {
        return store.intradaySymbols(date).size();
    }

    // ------------------------------------------------------------------ shortlist

    /** Top gainers and top losers of the pre-open session, ranked by indicative-open change. */
    public Map<String, Integer> shortlistRanks(PreOpenSnapshot snap) {
        int n = props.shortlistSize();
        List<PreOpenRow> valid = snap.rows().stream().filter(r -> r.iep() > 0 && r.prevClose() > 0).toList();
        Map<String, Integer> ranks = new HashMap<>();
        List<PreOpenRow> up = valid.stream().filter(r -> r.pChange() > 0)
                .sorted(Comparator.comparingDouble(PreOpenRow::pChange).reversed()).limit(n).toList();
        List<PreOpenRow> down = valid.stream().filter(r -> r.pChange() < 0)
                .sorted(Comparator.comparingDouble(PreOpenRow::pChange)).limit(n).toList();
        for (int i = 0; i < up.size(); i++) {
            ranks.put(up.get(i).symbol(), i + 1);
        }
        for (int i = 0; i < down.size(); i++) {
            ranks.put(down.get(i).symbol(), i + 1);
        }
        return ranks;
    }

    // ------------------------------------------------------------------ strategy

    /** Exit rule from the configuration (used by the Trade Setups screen and the daily analysis). */
    public StrategyEngine.ExitSpec defaultExit() {
        return StrategyEngine.ExitSpec.of(props.exitMode(), props.emaPeriod(), props.emaTf(), StrategyEngine.ExitSpec.REVERSAL);
    }

    public StrategyEngine engine() {
        return engine(defaultExit());
    }

    public StrategyEngine engine(StrategyEngine.ExitSpec exit) {
        return new StrategyEngine(new StrategyEngine.Params(props.minGapPct(), props.minStopPct(),
                props.reversalCandles(), props.squareOff(), exit));
    }

    /** Number of fully formed candles; for a day still in progress the current minute is not yet complete. */
    int completeCount(LocalDate date, List<Candle> candles) {
        LocalDateTime now = LocalDateTime.now(props.zoneId());
        if (!date.equals(now.toLocalDate()) || now.toLocalTime().isAfter(LocalTime.of(15, 31))) {
            return candles.size();
        }
        LocalTime t = now.toLocalTime();
        int n = 0;
        for (Candle c : candles) {
            if (!Candle.start(c).plusMinutes(1).isAfter(t)) {
                n++;
            }
        }
        return n;
    }

    public SetupReport setups(LocalDate date) {
        return setups(date, defaultExit());
    }

    public SetupReport setups(LocalDate date, StrategyEngine.ExitSpec exit) {
        Optional<PreOpenSnapshot> pre = preOpen(date);
        if (pre.isEmpty()) {
            return new SetupReport(date.toString(), List.of(), stats(List.of()));
        }
        Map<String, Integer> ranks = shortlistRanks(pre.get());
        StrategyEngine engine = engine(exit);
        List<TradeSetup> out = new ArrayList<>();
        for (PreOpenRow row : pre.get().rows()) {
            Optional<IntradaySeries> s = series(date, row.symbol());
            if (s.isEmpty() || row.iep() <= 0) {
                continue;
            }
            List<Candle> candles = CandleBuilder.build(s.get());
            out.add(engine.evaluate(row, ranks.getOrDefault(row.symbol(), 0), candles, completeCount(date, candles)));
        }
        out.sort(Comparator.comparingDouble((TradeSetup t) -> Math.abs(t.preOpenPct())).reversed());
        return new SetupReport(date.toString(), out, stats(out));
    }

    private SetupStats stats(List<TradeSetup> list) {
        int triggered = 0;
        int a = 0;
        int b = 0;
        int wins = 0;
        int losses = 0;
        int open = 0;
        double total = 0;
        for (TradeSetup t : list) {
            if (!"TRIGGERED".equals(t.status())) {
                continue;
            }
            triggered++;
            if ("09:16".equals(t.slot())) a++; else b++;
            if ("OPEN".equals(t.exitReason())) {
                open++;
                continue;
            }
            total += t.pnlPct();
            if (t.pnlPct() > 0) wins++; else if (t.pnlPct() < 0) losses++;
        }
        int closed = triggered - open;
        return new SetupStats(list.size(), triggered, a, b, wins, losses, open,
                closed == 0 ? 0 : round(wins * 100.0 / closed), closed == 0 ? 0 : round(total / closed), round(total));
    }

    // ------------------------------------------------------------------ single stock

    public Optional<StockDetail> detail(LocalDate date, String symbol) {
        return detail(date, symbol, defaultExit());
    }

    public Optional<StockDetail> detail(LocalDate date, String symbol, StrategyEngine.ExitSpec exit) {
        Optional<PreOpenSnapshot> pre = preOpen(date);
        Optional<IntradaySeries> s = series(date, symbol);
        if (s.isEmpty()) {
            return Optional.empty();
        }
        List<Candle> candles = CandleBuilder.build(s.get());
        PreOpenRow row = pre.flatMap(p -> p.rows().stream().filter(r -> r.symbol().equals(symbol)).findFirst())
                .orElse(null);
        TradeSetup setup = null;
        if (row != null && row.iep() > 0) {
            int rank = shortlistRanks(pre.get()).getOrDefault(symbol, 0);
            setup = engine(exit).evaluate(row, rank, candles, completeCount(date, candles));
        }
        return Optional.of(new StockDetail(date.toString(), symbol, row, s.get().toPoints(), candles, setup));
    }

    // ------------------------------------------------------------------ stayed high / stayed low

    public AnalysisReport analysis(LocalDate date) {
        Optional<PreOpenSnapshot> pre = preOpen(date);
        Map<String, Integer> counts = new TreeMap<>();
        List<Verdict> rows = new ArrayList<>();
        if (pre.isPresent()) {
            StrategyEngine engine = engine();
            for (PreOpenRow row : pre.get().rows()) {
                Optional<IntradaySeries> s = series(date, row.symbol());
                if (s.isEmpty() || row.iep() <= 0 || row.prevClose() <= 0) {
                    continue;
                }
                List<Candle> candles = CandleBuilder.build(s.get());
                if (candles.isEmpty()) {
                    continue;
                }
                TradeSetup setup = engine.evaluate(row, 0, candles, completeCount(date, candles));
                Verdict v = verdict(row, candles, setup);
                rows.add(v);
                counts.merge(v.verdict(), 1, Integer::sum);
            }
        }
        rows.sort(Comparator.comparingDouble((Verdict v) -> Math.abs(v.preOpenPct())).reversed());
        int gainers = (int) rows.stream().filter(v -> "GAINER".equals(v.bucket())).count();
        int losers = (int) rows.stream().filter(v -> "LOSER".equals(v.bucket())).count();
        return new AnalysisReport(date.toString(), counts,
                gainers == 0 ? 0 : round(counts.getOrDefault("STAYED_HIGH", 0) * 100.0 / gainers),
                losers == 0 ? 0 : round(counts.getOrDefault("STAYED_LOW", 0) * 100.0 / losers), rows);
    }

    private Verdict verdict(PreOpenRow row, List<Candle> candles, TradeSetup setup) {
        Candle first = candles.get(0);
        double open = first.open();
        double close = candles.get(candles.size() - 1).close();
        double high = Double.NEGATIVE_INFINITY;
        double low = Double.POSITIVE_INFINITY;
        String highTime = "";
        String lowTime = "";
        int above = 0;
        int below = 0;
        for (Candle c : candles) {
            if (c.high() > high) {
                high = c.high();
                highTime = c.time();
            }
            if (c.low() < low) {
                low = c.low();
                lowTime = c.time();
            }
            if (c.close() > row.prevClose()) above++;
            if (c.close() < row.prevClose()) below++;
        }
        double ratioAbove = above * 100.0 / candles.size();
        double ratioBelow = below * 100.0 / candles.size();
        double sustain = props.sustainRatio() * 100.0;
        String bucket = row.pChange() >= props.minGapPct() ? "GAINER" : row.pChange() <= -props.minGapPct() ? "LOSER" : "FLAT";
        String verdict;
        switch (bucket) {
            case "GAINER" -> verdict = ratioAbove >= sustain && close > row.prevClose() ? "STAYED_HIGH"
                    : close < row.prevClose() ? "REVERSED_DOWN" : "CHOPPY";
            case "LOSER" -> verdict = ratioBelow >= sustain && close < row.prevClose() ? "STAYED_LOW"
                    : close > row.prevClose() ? "REVERSED_UP" : "CHOPPY";
            default -> verdict = "NO_GAP";
        }
        String dir = Candle.green(first) ? "GREEN" : Candle.red(first) ? "RED" : "DOJI";
        boolean agrees = ("GAINER".equals(bucket) && "GREEN".equals(dir)) || ("LOSER".equals(bucket) && "RED".equals(dir));
        boolean traded = "TRIGGERED".equals(setup.status());
        return new Verdict(row.symbol(), bucket, row.pChange(), row.prevClose(), row.iep(), round(open), round(high),
                round(low), round(close), round((close - row.prevClose()) / row.prevClose() * 100.0),
                round((close - row.iep()) / row.iep() * 100.0), round(ratioAbove), round(ratioBelow), highTime,
                lowTime, dir, agrees, verdict, traded ? setup.pnlPct() : null, traded ? setup.slot() : null);
    }

    // ------------------------------------------------------------------ history

    public List<LeaderRow> leaderboard() {
        Map<String, int[]> acc = new HashMap<>();
        Map<String, double[]> pnl = new HashMap<>();
        for (LocalDate d : store.dates()) {
            if (!store.exists(d, "preopen.json") || store.intradaySymbols(d).isEmpty()) {
                continue;
            }
            for (Verdict v : analysis(d).rows()) {
                int[] a = acc.computeIfAbsent(v.symbol(), k -> new int[7]);
                a[0]++;
                if ("GAINER".equals(v.bucket())) a[1]++;
                if ("STAYED_HIGH".equals(v.verdict())) a[2]++;
                if ("LOSER".equals(v.bucket())) a[3]++;
                if ("STAYED_LOW".equals(v.verdict())) a[4]++;
                if (v.tradePnlPct() != null) {
                    a[5]++;
                    if (v.tradePnlPct() > 0) a[6]++;
                    pnl.computeIfAbsent(v.symbol(), k -> new double[1])[0] += v.tradePnlPct();
                }
            }
        }
        List<LeaderRow> out = new ArrayList<>();
        acc.forEach((sym, a) -> {
            int directional = a[1] + a[3];
            int sustained = a[2] + a[4];
            if (directional == 0) {
                return;
            }
            double avg = a[5] == 0 ? 0 : round(pnl.getOrDefault(sym, new double[1])[0] / a[5]);
            out.add(new LeaderRow(sym, a[0], a[1], a[2], a[3], a[4], a[5], a[6], avg,
                    directional == 0 ? 0 : round(sustained * 100.0 / directional)));
        });
        out.sort(Comparator.comparingDouble(LeaderRow::sustainScore).reversed()
                .thenComparing(Comparator.comparingInt(LeaderRow::days).reversed()));
        return out;
    }

    private static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
