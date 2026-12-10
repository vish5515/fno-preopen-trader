package com.vishwas.fnotrader.web;

import java.util.List;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.vishwas.fnotrader.config.NseProperties;
import com.vishwas.fnotrader.job.CaptureJobs;
import com.vishwas.fnotrader.model.Models.PreOpenRow;
import com.vishwas.fnotrader.service.AnalysisService;
import com.vishwas.fnotrader.service.AutoPaperService;
import com.vishwas.fnotrader.service.BackfillService;
import com.vishwas.fnotrader.service.DbSyncService;
import com.vishwas.fnotrader.service.ExitCompareService;
import com.vishwas.fnotrader.service.StrategyEngine;
import com.vishwas.fnotrader.service.PaperService;
import com.vishwas.fnotrader.service.PaperService.LiveOpen;
import com.vishwas.fnotrader.service.PaperService.LivePos;
import com.vishwas.fnotrader.service.PaperService.SimRequest;
import com.vishwas.fnotrader.service.PaperService.SimResult;
import com.vishwas.fnotrader.service.PaperService.StrategySummary;
import com.vishwas.fnotrader.service.PaperService.TradeRow;
import com.vishwas.fnotrader.service.PicksService;
import com.vishwas.fnotrader.service.PicksService.PicksReport;
import com.vishwas.fnotrader.service.PredictionService;
import com.vishwas.fnotrader.service.PredictionService.Prediction;
import com.vishwas.fnotrader.service.PredictionService.Study;
import com.vishwas.fnotrader.store.HistoryDb;
import com.vishwas.fnotrader.store.HistoryDb.DbCounts;

@RestController
@RequestMapping("/api")
public class ToolsController {

    public record DbStatus(DbCounts counts, BackfillService.Progress backfill) {
    }

    private final PicksService picks;
    private final PaperService paper;
    private final PredictionService prediction;
    private final AnalysisService analysis;
    private final HistoryDb db;
    private final BackfillService backfill;
    private final DbSyncService sync;
    private final AutoPaperService autoPaper;
    private final ExitCompareService compare;
    private final CaptureJobs jobs;
    private final NseProperties props;

    public ToolsController(PicksService picks, PaperService paper, PredictionService prediction,
                           AnalysisService analysis, HistoryDb db, BackfillService backfill, DbSyncService sync,
                           AutoPaperService autoPaper, ExitCompareService compare, CaptureJobs jobs, NseProperties props) {
        this.picks = picks;
        this.paper = paper;
        this.prediction = prediction;
        this.analysis = analysis;
        this.db = db;
        this.backfill = backfill;
        this.sync = sync;
        this.autoPaper = autoPaper;
        this.compare = compare;
        this.jobs = jobs;
        this.props = props;
    }

    // ------------------------------------------------------------------ picks

    @GetMapping("/picks")
    public PicksReport picks(@RequestParam(required = false) String date) {
        return picks.picks(analysis.resolve(date));
    }

    // ------------------------------------------------------------------ database / study

    @GetMapping("/db/status")
    public DbStatus dbStatus() {
        return new DbStatus(db.counts(), backfill.progress());
    }

    @PostMapping("/db/sync")
    public Map<String, String> dbSync() {
        jobs.runAsync("db-sync", sync::syncAll);
        return Map.of("message", "Database sync queued");
    }

    @PostMapping("/db/backfill")
    public Map<String, String> dbBackfill(@RequestParam(required = false) Integer days) {
        boolean started = backfill.start(days == null ? props.backfillDays() : days);
        return Map.of("message", started ? "History download started" : "History download is already running");
    }

    @GetMapping("/study/ranking")
    public List<Prediction> ranking(@RequestParam(required = false) String date) {
        return analysis.preOpen(analysis.resolve(date)).map(s -> s.rows().stream()
                .filter(r -> Math.abs(r.pChange()) >= props.minGapPct() && r.iep() > 0)
                .map((PreOpenRow r) -> prediction.predict(r.symbol(), r.pChange(), analysis.resolve(date)))
                .sorted((a, b) -> Double.compare(Math.abs(b.probPct() - 50), Math.abs(a.probPct() - 50)))
                .toList()).orElse(List.of());
    }

    @GetMapping("/study/{symbol}")
    public Study study(@PathVariable String symbol, @RequestParam(required = false) String date) {
        double gap = analysis.preOpen(analysis.resolve(date))
                .flatMap(s -> s.rows().stream().filter(r -> r.symbol().equals(symbol)).findFirst())
                .map(PreOpenRow::pChange).orElse(0.0);
        return prediction.study(symbol, gap);
    }

    // ------------------------------------------------------------------ auto paper-trader

    @GetMapping("/auto/report")
    public AutoPaperService.Report autoReport() {
        return autoPaper.report();
    }

    @PostMapping("/auto/run/{stage}")
    public Map<String, String> autoRun(@PathVariable String stage, @RequestParam(defaultValue = "false") boolean force) {
        String s = stage.toUpperCase();
        if (!s.equals("C1") && !s.equals("C5")) {
            throw new IllegalArgumentException("Stage must be C1 (09:16) or C5 (09:20)");
        }
        jobs.runAsync("auto-" + s, () -> autoPaper.enter(s, force));
        return Map.of("message", "Auto paper entry " + s + " queued");
    }

    @PostMapping("/auto/monitor")
    public Map<String, String> autoMonitor() {
        jobs.runAsync("auto-monitor", () -> autoPaper.monitor(true));
        return Map.of("message", "Exit check queued");
    }

    // ------------------------------------------------------------------ paper trading

    @GetMapping("/paper/symbols")
    public List<String> symbols() {
        return analysis.latestDate().flatMap(analysis::preOpen)
                .map(s -> s.rows().stream().map(PreOpenRow::symbol).sorted().toList()).orElse(List.of());
    }

    @PostMapping("/paper/simulate")
    public SimResult simulate(@RequestBody SimRequest req) {
        return paper.simulate(req);
    }

    @GetMapping("/paper/strategy-test")
    public StrategySummary strategyTest(@RequestParam(required = false) String date,
                                        @RequestParam(required = false) Double sl, @RequestParam(required = false) Double tp,
                                        @RequestParam(required = false) String exit, @RequestParam(required = false) Integer ema,
                                        @RequestParam(required = false) Integer tf) {
        return paper.strategyTest(analysis.resolve(date), sl, tp,
                StrategyEngine.ExitSpec.of(exit, ema, tf, analysis.defaultExit()));
    }

    @GetMapping("/paper/compare")
    public ExitCompareService.Comparison compare(@RequestParam(required = false) String date,
                                                 @RequestParam(defaultValue = "3") int top,
                                                 @RequestParam(required = false) Double sl, @RequestParam(required = false) Double tp) {
        return compare.compare(analysis.resolve(date), Math.max(1, Math.min(top, 10)), sl, tp);
    }

    @PostMapping("/paper/live/open")
    public TradeRow openLive(@RequestBody LiveOpen req) {
        return paper.openLive(req);
    }

    @GetMapping("/paper/live/positions")
    public List<LivePos> positions() {
        return paper.positions();
    }

    @PostMapping("/paper/live/close/{id}")
    public TradeRow closeLive(@PathVariable long id) {
        return paper.closeLive(id);
    }

    @GetMapping("/paper/journal")
    public List<TradeRow> journal() {
        return paper.journal();
    }

    @DeleteMapping("/paper/journal/{id}")
    public ResponseEntity<Void> deleteTrade(@PathVariable long id) {
        paper.delete(id);
        return ResponseEntity.noContent().build();
    }
}
