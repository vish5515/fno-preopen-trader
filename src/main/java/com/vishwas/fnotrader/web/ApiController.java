package com.vishwas.fnotrader.web;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.vishwas.fnotrader.config.NseProperties;
import com.vishwas.fnotrader.job.CaptureJobs;
import com.vishwas.fnotrader.model.Models.MoverSnapshot;
import com.vishwas.fnotrader.model.Models.PreOpenSnapshot;
import com.vishwas.fnotrader.model.Models.StatusInfo;
import com.vishwas.fnotrader.service.AnalysisService;
import com.vishwas.fnotrader.service.AnalysisService.AnalysisReport;
import com.vishwas.fnotrader.service.AnalysisService.LeaderRow;
import com.vishwas.fnotrader.service.AnalysisService.SetupReport;
import com.vishwas.fnotrader.service.AnalysisService.StockDetail;
import com.vishwas.fnotrader.service.CaptureService;
import com.vishwas.fnotrader.service.StrategyEngine;
import com.vishwas.fnotrader.store.DataStore;

@RestController
@RequestMapping("/api")
public class ApiController {

    private final AnalysisService analysis;
    private final CaptureService capture;
    private final CaptureJobs jobs;
    private final DataStore store;
    private final NseProperties props;

    public ApiController(AnalysisService analysis, CaptureService capture, CaptureJobs jobs, DataStore store,
                         NseProperties props) {
        this.analysis = analysis;
        this.capture = capture;
        this.jobs = jobs;
        this.store = store;
        this.props = props;
    }

    @GetMapping("/status")
    public StatusInfo status() {
        LocalDateTime now = LocalDateTime.now(props.zoneId());
        LocalDate latest = analysis.latestDate().orElse(null);
        return new StatusInfo(now.withNano(0).toString(),
                now.getDayOfWeek() != DayOfWeek.SATURDAY && now.getDayOfWeek() != DayOfWeek.SUNDAY,
                store.dates().stream().filter(d -> store.exists(d, "preopen.json")).map(LocalDate::toString).toList(),
                latest == null ? null : latest.toString(), latest != null,
                latest == null ? List.of() : analysis.storedMoverSlots(latest),
                latest == null ? 0 : analysis.intradayCount(latest), capture.recentActivity());
    }

    @GetMapping("/preopen")
    public ResponseEntity<PreOpenSnapshot> preOpen(@RequestParam(required = false) String date) {
        return analysis.preOpen(analysis.resolve(date)).map(ResponseEntity::ok)
                .orElse(ResponseEntity.noContent().build());
    }

    @GetMapping("/preopen/shortlist")
    public Map<String, Integer> shortlist(@RequestParam(required = false) String date) {
        return analysis.preOpen(analysis.resolve(date)).map(analysis::shortlistRanks).orElse(Map.of());
    }

    @GetMapping(value = "/preopen/csv", produces = "text/csv")
    public ResponseEntity<String> preOpenCsv(@RequestParam(required = false) String date) {
        LocalDate d = analysis.resolve(date);
        return store.readText(d, "preopen-fo.csv")
                .map(csv -> ResponseEntity.ok()
                        .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"MW-PRE-OPEN-FO-" + d + ".csv\"")
                        .contentType(MediaType.parseMediaType("text/csv")).body(csv))
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/movers")
    public Map<String, MoverSnapshot> movers(@RequestParam(required = false) String date) {
        return analysis.movers(analysis.resolve(date));
    }

    @GetMapping("/setups")
    public SetupReport setups(@RequestParam(required = false) String date, @RequestParam(required = false) String exit,
                              @RequestParam(required = false) Integer ema, @RequestParam(required = false) Integer tf) {
        return analysis.setups(analysis.resolve(date), StrategyEngine.ExitSpec.of(exit, ema, tf, analysis.defaultExit()));
    }

    @GetMapping("/analysis")
    public AnalysisReport analysisReport(@RequestParam(required = false) String date) {
        return analysis.analysis(analysis.resolve(date));
    }

    @GetMapping("/leaderboard")
    public List<LeaderRow> leaderboard() {
        return analysis.leaderboard();
    }

    @GetMapping("/stock/{symbol}")
    public ResponseEntity<StockDetail> stock(@PathVariable String symbol, @RequestParam(required = false) String date,
                                             @RequestParam(required = false) String exit,
                                             @RequestParam(required = false) Integer ema, @RequestParam(required = false) Integer tf) {
        Optional<StockDetail> d = analysis.detail(analysis.resolve(date), symbol,
                StrategyEngine.ExitSpec.of(exit, ema, tf, analysis.defaultExit()));
        return d.map(ResponseEntity::ok).orElse(ResponseEntity.noContent().build());
    }

    @PostMapping("/capture/preopen")
    public Map<String, String> capturePreOpen() {
        jobs.runAsync("preopen", jobs::capturePreOpen);
        return Map.of("message", "Pre-open capture queued");
    }

    @PostMapping("/capture/movers/{slot}")
    public ResponseEntity<Map<String, String>> captureMovers(@PathVariable String slot) {
        String s = slot.toUpperCase();
        if (!CaptureService.SLOTS.contains(s)) {
            return ResponseEntity.badRequest().body(Map.of("message", "Slot must be one of " + CaptureService.SLOTS));
        }
        jobs.runAsync("movers-" + s, () -> capture.captureMovers(s));
        return ResponseEntity.ok(Map.of("message", "Movers " + s + " capture queued"));
    }

    @PostMapping("/capture/intraday/{scope}")
    public ResponseEntity<Map<String, String>> captureIntraday(@PathVariable String scope) {
        switch (scope) {
            case "shortlist" -> jobs.runAsync("intraday-shortlist", jobs::captureShortlistIntraday);
            case "all" -> jobs.runAsync("intraday-all", jobs::captureAllIntraday);
            default -> {
                return ResponseEntity.badRequest().body(Map.of("message", "Scope must be shortlist or all"));
            }
        }
        return ResponseEntity.ok(Map.of("message", "Intraday " + scope + " capture queued"));
    }
}
