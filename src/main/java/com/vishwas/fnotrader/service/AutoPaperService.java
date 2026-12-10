package com.vishwas.fnotrader.service;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedDeque;

import org.springframework.stereotype.Service;

import com.vishwas.fnotrader.config.NseProperties;
import com.vishwas.fnotrader.model.Models.Candle;
import com.vishwas.fnotrader.model.Models.IntradaySeries;
import com.vishwas.fnotrader.model.Models.PreOpenRow;
import com.vishwas.fnotrader.model.Models.PreOpenSnapshot;
import com.vishwas.fnotrader.model.Models.TradeSetup;
import com.vishwas.fnotrader.service.PaperService.LiveOpen;
import com.vishwas.fnotrader.service.PaperService.LivePos;
import com.vishwas.fnotrader.service.PaperService.TradeRow;
import com.vishwas.fnotrader.service.PicksService.Pick;
import com.vishwas.fnotrader.service.PicksService.PickStage;

/**
 * Forward paper-trading of the strategy: at 09:16 and 09:20 the top picks are "bought" as ATM options at the real NSE
 * price; each position is closed by the same exit rules as the strategy (reversal candle, stop, 15:15). No real orders.
 */
@Service
public class AutoPaperService {

    public record Summary(int trades, int wins, int losses, double winRatePct, double totalRs, double avgRs,
                          double bestRs, double worstRs) {
    }

    public record DayPnl(String date, int trades, int wins, double pnlRs, double cumulativeRs) {
    }

    public record Report(boolean enabled, int lots, int picksPerSide, String exitLabel, List<LivePos> open, Summary summary,
                         List<DayPnl> days, List<TradeRow> trades, List<String> log) {
    }

    private static final String MODE = "AUTO";

    private final PicksService picks;
    private final PaperService paper;
    private final AnalysisService analysis;
    private final CaptureService capture;
    private final NseProperties props;
    private final ConcurrentLinkedDeque<String> log = new ConcurrentLinkedDeque<>();

    public AutoPaperService(PicksService picks, PaperService paper, AnalysisService analysis, CaptureService capture,
                            NseProperties props) {
        this.picks = picks;
        this.paper = paper;
        this.analysis = analysis;
        this.capture = capture;
        this.props = props;
    }

    // ------------------------------------------------------------------ entries

    /** @param stage C1 (enter at 09:16) or C5 (enter at 09:20) */
    public synchronized String enter(String stage, boolean force) {
        if (!props.autoPaperEnabled()) {
            return note("Auto paper-trader is disabled (nse.auto-paper-enabled).");
        }
        LocalDateTime now = LocalDateTime.now(props.zoneId());
        LocalTime t = now.toLocalTime();
        boolean weekday = now.getDayOfWeek() != DayOfWeek.SATURDAY && now.getDayOfWeek() != DayOfWeek.SUNDAY;
        LocalTime from = "C1".equals(stage) ? LocalTime.of(9, 16) : LocalTime.of(9, 20);
        if (!force && !(weekday && !t.isBefore(from) && t.isBefore(from.plusMinutes(10)))) {
            return note("Auto " + stage + ": outside its entry window (" + from + "-" + from.plusMinutes(10) + "), nothing entered.");
        }
        LocalDate date = force ? analysis.latestDate().orElse(now.toLocalDate()) : now.toLocalDate();
        String slot = "C1".equals(stage) ? "09:16" : "09:20";
        Optional<PickStage> st = picks.picks(date).stages().stream().filter(s -> s.stage().equals(stage)).findFirst();
        if (st.isEmpty() || !st.get().available()) {
            return note("Auto " + stage + ": no picks available (waiting for candle data).");
        }
        List<Pick> chosen = new ArrayList<>(st.get().longs());
        chosen.addAll(st.get().shorts());
        int opened = 0;
        int skipped = 0;
        for (Pick p : chosen) {
            if (!slot.equals(p.slot())) {
                skipped++; // already running since 09:16
                continue;
            }
            if (alreadyTraded(now.toLocalDate(), p.symbol())) {
                skipped++;
                continue;
            }
            try {
                paper.open(new LiveOpen(p.symbol(), p.instrument(), "BUY", props.autoPaperLots(), null), MODE,
                        "Auto " + stage + " pick #" + p.rank() + " " + p.side() + ", score " + p.score());
                opened++;
            } catch (RuntimeException e) {
                skipped++;
                note("Auto " + stage + " " + p.symbol() + ": could not open - " + e.getMessage());
            }
        }
        return note("Auto " + stage + ": opened " + opened + " paper position(s), skipped " + skipped + ".");
    }

    private boolean alreadyTraded(LocalDate date, String symbol) {
        return paper.journal().stream().anyMatch(t -> MODE.equals(t.mode()) && t.date().equals(date.toString())
                && t.symbol().equals(symbol));
    }

    // ------------------------------------------------------------------ exits

    /** Closes positions left from earlier days (application was not running to manage them). */
    public synchronized void closeStale() {
        LocalDate today = LocalDate.now(props.zoneId());
        for (TradeRow t : paper.journal()) {
            if (MODE.equals(t.mode()) && "OPEN".equals(t.status()) && LocalDate.parse(t.date()).isBefore(today)) {
                paper.closeUnmanaged(t.id(), "NOT_MANAGED");
                note("Closed stale position #" + t.id() + " " + t.symbol() + " (no exit data) with zero P&L.");
            }
        }
    }

    /** Applies the strategy exit rules to every open auto position; {@code refresh} downloads fresh 1-minute data first. */
    public synchronized void monitor(boolean refresh) {
        List<TradeRow> open = paper.journal().stream()
                .filter(t -> MODE.equals(t.mode()) && "OPEN".equals(t.status())).toList();
        if (open.isEmpty()) {
            return;
        }
        LocalDateTime now = LocalDateTime.now(props.zoneId());
        LocalDate today = now.toLocalDate();
        List<TradeRow> todays = open.stream().filter(t -> t.date().equals(today.toString())).toList();
        if (refresh && !todays.isEmpty()) {
            capture.captureIntraday(todays.stream().map(TradeRow::symbol).distinct().toList(), "open auto positions");
        }
        Optional<PreOpenSnapshot> pre = analysis.preOpen(today);
        StrategyEngine engine = analysis.engine(exitSpec());
        boolean squareOff = !now.toLocalTime().isBefore(props.squareOff());
        for (TradeRow t : todays) {
            String reason = squareOff ? "SQUARE_OFF" : null;
            if (reason == null && pre.isPresent()) {
                Optional<PreOpenRow> row = pre.get().rows().stream().filter(r -> r.symbol().equals(t.symbol())).findFirst();
                Optional<IntradaySeries> s = analysis.series(today, t.symbol());
                if (row.isPresent() && s.isPresent()) {
                    List<Candle> candles = CandleBuilder.build(s.get());
                    TradeSetup setup = engine.evaluate(row.get(), 0, candles, analysis.completeCount(today, candles));
                    if ("TRIGGERED".equals(setup.status()) && setup.exitReason() != null && !"OPEN".equals(setup.exitReason())) {
                        reason = setup.exitReason();
                    }
                }
            }
            if (reason != null) {
                try {
                    TradeRow closed = paper.close(t.id(), reason);
                    note("Closed #" + t.id() + " " + t.symbol() + " " + t.instrument() + " on " + reason + ": "
                            + String.format(java.util.Locale.ENGLISH, "%+.0f", closed.pnlRs()) + " Rs.");
                } catch (RuntimeException e) {
                    note("Could not close #" + t.id() + " " + t.symbol() + ": " + e.getMessage());
                }
            }
        }
    }

    // ------------------------------------------------------------------ report

    public Report report() {
        List<TradeRow> all = paper.journal().stream().filter(t -> MODE.equals(t.mode())).toList();
        List<TradeRow> closed = all.stream().filter(t -> "CLOSED".equals(t.status()) && !"NOT_MANAGED".equals(t.exitReason())).toList();
        List<LivePos> open = all.stream().filter(t -> "OPEN".equals(t.status())).map(t -> paper.markOf(t)).toList();
        double total = closed.stream().mapToDouble(t -> t.pnlRs() == null ? 0 : t.pnlRs()).sum();
        int wins = (int) closed.stream().filter(t -> t.pnlRs() != null && t.pnlRs() > 0).count();
        int losses = (int) closed.stream().filter(t -> t.pnlRs() != null && t.pnlRs() < 0).count();
        Summary summary = new Summary(closed.size(), wins, losses, closed.isEmpty() ? 0 : round(wins * 100.0 / closed.size()),
                round(total), closed.isEmpty() ? 0 : round(total / closed.size()),
                closed.stream().mapToDouble(t -> t.pnlRs() == null ? 0 : t.pnlRs()).max().orElse(0),
                closed.stream().mapToDouble(t -> t.pnlRs() == null ? 0 : t.pnlRs()).min().orElse(0));
        Map<String, double[]> byDay = new TreeMap<>();
        for (TradeRow t : closed) {
            double[] a = byDay.computeIfAbsent(t.date(), k -> new double[3]);
            a[0]++;
            if (t.pnlRs() != null && t.pnlRs() > 0) a[1]++;
            a[2] += t.pnlRs() == null ? 0 : t.pnlRs();
        }
        List<DayPnl> days = new ArrayList<>();
        double cum = 0;
        for (Map.Entry<String, double[]> e : byDay.entrySet()) {
            cum += e.getValue()[2];
            days.add(new DayPnl(e.getKey(), (int) e.getValue()[0], (int) e.getValue()[1], round(e.getValue()[2]), round(cum)));
        }
        List<TradeRow> trades = new ArrayList<>(all);
        trades.sort(Comparator.comparingLong(TradeRow::id).reversed());
        return new Report(props.autoPaperEnabled(), props.autoPaperLots(), props.picksCount(), exitSpec().label(), open, summary, days,
                trades, new ArrayList<>(log));
    }

    /** Exit rule of the auto paper-trader (default: candle closes beyond the EMA). */
    StrategyEngine.ExitSpec exitSpec() {
        return StrategyEngine.ExitSpec.of(props.autoPaperExit(), props.autoPaperEmaPeriod(), props.autoPaperEmaTf(),
                StrategyEngine.ExitSpec.REVERSAL);
    }

    private String note(String message) {
        log.addFirst(LocalTime.now(props.zoneId()).withNano(0) + "  " + message);
        while (log.size() > 60) {
            log.removeLast();
        }
        return message;
    }

    private static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
