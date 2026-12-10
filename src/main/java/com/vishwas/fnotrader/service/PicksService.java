package com.vishwas.fnotrader.service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import com.vishwas.fnotrader.config.NseProperties;
import com.vishwas.fnotrader.model.Models.Candle;
import com.vishwas.fnotrader.model.Models.IntradaySeries;
import com.vishwas.fnotrader.model.Models.PreOpenRow;
import com.vishwas.fnotrader.model.Models.PreOpenSnapshot;
import com.vishwas.fnotrader.model.Models.TradeSetup;
import com.vishwas.fnotrader.service.PredictionService.Prediction;

/**
 * Ready-made trade lists at three moments: after the pre-open session, after the 09:15 candle (09:16 entry) and after
 * the 09:19 candle (09:20 entry). Every stock gets a 0-100 score built from fixed, visible rules.
 */
@Service
public class PicksService {

    public record Pick(int rank, String symbol, String side, String instrument, double score, double gapPct, double iep,
                       double prevClose, double imbalancePct, String slot, Double entry, Double stop, Double target,
                       Double riskPct, Double movePct, Double probPct, int histDays, String confidence,
                       String candleDir, String action, List<String> reasons) {
    }

    public record PickStage(String stage, String title, boolean available, String asOf, String note, List<Pick> longs,
                            List<Pick> shorts) {
    }

    public record PicksReport(String date, boolean live, String dataTime, List<PickStage> stages) {
    }

    private record Candidate(PreOpenRow row, int dir, Prediction pred, double liquidity) {
    }

    private final AnalysisService analysis;
    private final PredictionService prediction;
    private final NseProperties props;

    public PicksService(AnalysisService analysis, PredictionService prediction, NseProperties props) {
        this.analysis = analysis;
        this.prediction = prediction;
        this.props = props;
    }

    public PicksReport picks(LocalDate date) {
        Optional<PreOpenSnapshot> pre = analysis.preOpen(date);
        LocalDateTime now = LocalDateTime.now(props.zoneId());
        boolean live = date.equals(now.toLocalDate()) && now.toLocalTime().isBefore(LocalTime.of(15, 31));
        if (pre.isEmpty()) {
            return new PicksReport(date.toString(), live, "", List.of());
        }
        List<PreOpenRow> valid = pre.get().rows().stream().filter(r -> r.iep() > 0 && r.prevClose() > 0).toList();
        List<Double> turnovers = valid.stream().map(PreOpenRow::turnover).sorted().toList();
        List<Candidate> candidates = new ArrayList<>();
        for (PreOpenRow r : valid) {
            int dir = r.pChange() >= props.minGapPct() ? 1 : r.pChange() <= -props.minGapPct() ? -1 : 0;
            if (dir != 0) {
                double rankPct = turnovers.isEmpty() ? 0
                        : (double) java.util.Collections.binarySearch(turnovers, r.turnover()) / turnovers.size();
                candidates.add(new Candidate(r, dir, prediction.predict(r.symbol(), r.pChange(), date), Math.max(0, rankPct)));
            }
        }
        StrategyEngine engine = analysis.engine(StrategyEngine.ExitSpec.REVERSAL);
        List<PickStage> stages = new ArrayList<>();
        stages.add(preOpenStage(pre.get(), candidates));
        stages.add(candleStage("C1", "After the 09:15 candle - enter at 09:16", 1, date, candidates, engine));
        stages.add(candleStage("C5", "After the 09:19 candle - enter at 09:20", 5, date, candidates, engine));
        return new PicksReport(date.toString(), live, pre.get().dataTime(), stages);
    }

    // ------------------------------------------------------------------ stage 1: pre-open only

    private PickStage preOpenStage(PreOpenSnapshot snap, List<Candidate> candidates) {
        List<Pick> all = new ArrayList<>();
        for (Candidate c : candidates) {
            double score = baseScore(c);
            List<String> why = baseReasons(c);
            String action = c.dir() > 0 ? "WATCH: buy CALL at 09:16 if the 09:15 candle closes GREEN"
                    : "WATCH: buy PUT at 09:16 if the 09:15 candle closes RED";
            all.add(pick(c, score, "WATCH", null, null, null, null, null, null, action, why));
        }
        return new PickStage("PRE", "Pre-open view - watch list before the market opens", true, snap.dataTime(),
                "Ranked on gap size, buy/sell order imbalance, liquidity and the stock's own history.",
                top(all, 1), top(all, -1));
    }

    // ------------------------------------------------------------------ stage 2/3: after candles

    private PickStage candleStage(String stage, String title, int needed, LocalDate date, List<Candidate> candidates,
                                  StrategyEngine engine) {
        List<Pick> all = new ArrayList<>();
        int stocksWithData = 0;
        int ready = 0;
        String asOf = "";
        for (Candidate c : candidates) {
            Optional<IntradaySeries> s = analysis.series(date, c.row().symbol());
            if (s.isEmpty()) {
                continue;
            }
            List<Candle> candles = CandleBuilder.build(s.get());
            if (candles.isEmpty() || !"09:15".equals(candles.get(0).time())) {
                continue;
            }
            stocksWithData++;
            int complete = analysis.completeCount(date, candles);
            if (complete < needed || candles.size() < needed) {
                continue;
            }
            ready++;
            List<Candle> window = candles.subList(0, needed);
            asOf = "candles up to " + Candle.start(window.get(needed - 1)).plusMinutes(1);
            TradeSetup t = engine.evaluate(c.row(), 0, window, needed);
            if (!"TRIGGERED".equals(t.status()) || !"OPEN".equals(t.exitReason())) {
                continue;
            }
            all.add(candlePick(c, t, window, stage, needed));
        }
        boolean available = ready > 0;
        String note;
        if (!available) {
            note = stocksWithData == 0 ? "No 1-minute data stored yet for the gap stocks - it is read every minute after 09:16."
                    : "Waiting for the " + (needed == 1 ? "09:15" : "09:19") + " candle to complete.";
        } else {
            note = "Only stocks whose candles confirm the pre-open direction are listed (" + ready
                    + " gap stocks checked). Exit on the first reversal candle or at the stop.";
        }
        return new PickStage(stage, title, available, asOf, note, top(all, 1), top(all, -1));
    }

    private Pick candlePick(Candidate c, TradeSetup t, List<Candle> window, String stage, int needed) {
        int dir = c.dir();
        Candle first = window.get(0);
        double range = first.high() - first.low();
        double body = Math.abs(first.close() - first.open());
        double bodyRatio = range == 0 ? 0 : body / range;
        double score = baseScore(c);
        List<String> why = baseReasons(c);
        if ("09:16".equals(t.slot())) {
            score += 15 * (0.4 + 0.6 * bodyRatio);
            why.add("09:15 candle " + t.firstCandleDir() + ", body " + Math.round(bodyRatio * 100) + "% of its range");
        }
        double last = window.get(needed - 1).close();
        double net = (last - first.open()) / first.open() * 100 * dir;
        if (needed >= 5) {
            score += Math.min(Math.max(net, 0), 1.5) / 1.5 * 10;
            double hi = window.stream().mapToDouble(Candle::high).max().orElse(last);
            double lo = window.stream().mapToDouble(Candle::low).min().orElse(last);
            double pos = hi == lo ? 0.5 : (last - lo) / (hi - lo);
            double favour = dir > 0 ? pos : 1 - pos;
            score += favour * 5;
            why.add("5-minute block moved " + fmt(net) + "% with the trade; closed in the " + (dir > 0 ? "top " : "bottom ")
                    + Math.round(favour * 100) + "% of its range");
        }
        if ((last - c.row().iep()) * dir >= 0) {
            score += 5;
            why.add("Price is holding the right side of the pre-open price " + fmt2(c.row().iep()));
        }
        String slot = t.slot();
        String action;
        if ("09:16".equals(slot) && needed >= 5) {
            action = "RUNNING since 09:16 @ " + fmt2(t.entryPrice()) + " - hold until a reversal candle";
        } else if ("09:16".equals(slot)) {
            action = "ENTER at 09:16: " + (dir > 0 ? "buy CALL / buy futures" : "buy PUT / sell futures");
        } else {
            action = "ENTER at 09:20: " + (dir > 0 ? "buy CALL / buy futures" : "buy PUT / sell futures");
            why.add("09:15 candle opposed the gap, but the 09:15-09:19 block confirmed the direction");
        }
        double entry = t.entryPrice();
        double risk = Math.abs(entry - t.stopPrice());
        double target = dir > 0 ? entry + props.targetR() * risk : entry - props.targetR() * risk;
        return pick(c, score, slot, entry, t.stopPrice(), round(target), t.riskPct(), "09:16".equals(slot) && needed >= 5
                ? round((last - entry) / entry * 100 * dir) : null, t.firstCandleDir(), action, why);
    }

    // ------------------------------------------------------------------ scoring helpers

    private double baseScore(Candidate c) {
        double gap = Math.min(Math.abs(c.row().pChange()), 3.0) / 3.0 * 25;
        double imb = Math.max(-1, Math.min(1, c.row().imbalancePct() * c.dir() / 100.0)) * 15;
        double liq = c.liquidity() * 10;
        double hist = c.pred().sampleDays() >= 5 ? (c.pred().probPct() - 50) / 50.0 * 20 : 0;
        return gap + imb + liq + hist;
    }

    private List<String> baseReasons(Candidate c) {
        PreOpenRow r = c.row();
        List<String> why = new ArrayList<>();
        why.add("Pre-open " + (c.dir() > 0 ? "gap up " : "gap down ") + fmt(r.pChange()) + "% (" + fmt2(r.iep()) + " vs "
                + fmt2(r.prevClose()) + ")");
        if (r.imbalancePct() * c.dir() > 10) {
            why.add("Pre-open orders favour the move: " + (c.dir() > 0 ? "buyers" : "sellers") + " lead by "
                    + Math.round(Math.abs(r.imbalancePct())) + "%");
        } else if (r.imbalancePct() * c.dir() < -10) {
            why.add("Caution: pre-open orders lean against the move (" + Math.round(r.imbalancePct()) + "% imbalance)");
        }
        Prediction p = c.pred();
        if (p.sampleDays() >= 5) {
            why.add("History: this stock continued after similar gaps " + p.stockContinuePct() + "% of " + p.sampleDays()
                    + " days; blended probability " + p.probPct() + "%");
        } else if (p.sampleDays() > 0 || p.marketContinuePct() > 0) {
            why.add("Little history for this stock; market-wide continuation after such gaps is " + p.marketContinuePct() + "%");
        }
        return why;
    }

    private Pick pick(Candidate c, double score, String slot, Double entry, Double stop, Double target, Double risk,
                      Double move, String candleDir, String action, List<String> why) {
        PreOpenRow r = c.row();
        Prediction p = c.pred();
        return new Pick(0, r.symbol(), c.dir() > 0 ? "LONG" : "SHORT", c.dir() > 0 ? "CALL" : "PUT",
                round(Math.max(0, Math.min(100, score))), r.pChange(), r.iep(), r.prevClose(), r.imbalancePct(), slot,
                entry, stop, target, risk, move, p.sampleDays() > 0 || p.marketContinuePct() > 0 ? p.probPct() : null,
                p.sampleDays(), p.confidence(), candleDir, action, why);
    }

    private List<Pick> top(List<Pick> all, int dir) {
        String side = dir > 0 ? "LONG" : "SHORT";
        List<Pick> sorted = all.stream().filter(p -> p.side().equals(side))
                .sorted(Comparator.comparingDouble(Pick::score).reversed()).limit(props.picksCount())
                .collect(Collectors.toCollection(ArrayList::new));
        List<Pick> ranked = new ArrayList<>();
        for (int i = 0; i < sorted.size(); i++) {
            Pick p = sorted.get(i);
            ranked.add(new Pick(i + 1, p.symbol(), p.side(), p.instrument(), p.score(), p.gapPct(), p.iep(), p.prevClose(),
                    p.imbalancePct(), p.slot(), p.entry(), p.stop(), p.target(), p.riskPct(), p.movePct(), p.probPct(),
                    p.histDays(), p.confidence(), p.candleDir(), p.action(), p.reasons()));
        }
        return ranked;
    }

    private static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static String fmt(double v) {
        return String.format(java.util.Locale.ENGLISH, "%+.2f", v);
    }

    private static String fmt2(Double v) {
        return String.format(java.util.Locale.ENGLISH, "%.2f", v);
    }
}
