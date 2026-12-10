package com.vishwas.fnotrader.job;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.scheduling.annotation.Scheduled;

import com.vishwas.fnotrader.config.NseProperties;
import com.vishwas.fnotrader.model.Models.PreOpenSnapshot;
import com.vishwas.fnotrader.service.AnalysisService;
import com.vishwas.fnotrader.service.AutoPaperService;
import com.vishwas.fnotrader.service.BackfillService;
import com.vishwas.fnotrader.service.CaptureService;
import com.vishwas.fnotrader.service.DbSyncService;
import com.vishwas.fnotrader.store.HistoryDb;

/**
 * Daily capture timetable (IST, Mon-Fri) plus the catch-up that runs when the application starts:
 * <pre>
 * 09:05:30 / 09:12:30  pre-open F&amp;O table (+ CSV)      09:16-09:59 every minute  1-minute data of the shortlist
 * 09:30:10             gainers/losers after 15 minutes   09:45:10                  gainers/losers after 30 minutes
 * 15:45:00             1-minute data of every F&amp;O stock  16:05:00                  end-of-day gainers/losers
 * </pre>
 */
@Component
public class CaptureJobs implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(CaptureJobs.class);

    private final CaptureService capture;
    private final AnalysisService analysis;
    private final DbSyncService dbSync;
    private final BackfillService backfill;
    private final AutoPaperService autoPaper;
    private final HistoryDb historyDb;
    private final NseProperties props;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "nse-capture");
        t.setDaemon(true);
        return t;
    });

    public CaptureJobs(CaptureService capture, AnalysisService analysis, DbSyncService dbSync,
                       BackfillService backfill, AutoPaperService autoPaper, HistoryDb historyDb, NseProperties props) {
        this.capture = capture;
        this.analysis = analysis;
        this.dbSync = dbSync;
        this.backfill = backfill;
        this.autoPaper = autoPaper;
        this.historyDb = historyDb;
        this.props = props;
    }

    /** Queue work on the single capture thread so NSE is never hit in parallel. */
    public void runAsync(String name, Runnable task) {
        worker.submit(() -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                log.error("Capture task {} failed", name, e);
            }
        });
    }

    public void capturePreOpen() {
        capture.capturePreOpen();
    }

    public void captureShortlistIntraday() {
        Optional<LocalDate> date = analysis.latestDate();
        if (date.isEmpty()) {
            return;
        }
        analysis.preOpen(date.get()).ifPresent(snap -> {
            List<String> symbols = List.copyOf(analysis.shortlistRanks(snap).keySet());
            capture.captureIntraday(symbols, "shortlist of " + symbols.size());
        });
    }

    public void captureAllIntraday() {
        Optional<LocalDate> date = analysis.latestDate();
        if (date.isEmpty()) {
            return;
        }
        analysis.preOpen(date.get()).ifPresent(snap -> {
            List<String> symbols = snap.rows().stream().filter(r -> r.iep() > 0)
                    .map(r -> r.symbol()).toList();
            capture.captureIntraday(symbols, "all " + symbols.size() + " F&O stocks");
        });
    }

    // ------------------------------------------------------------------ schedule

    @Scheduled(cron = "30 5 9 * * MON-FRI", zone = "${nse.zone}")
    void preOpenEarly() {
        if (props.schedulerEnabled()) runAsync("preopen-early", capture::capturePreOpen);
    }

    @Scheduled(cron = "30 12 9 * * MON-FRI", zone = "${nse.zone}")
    void preOpenFinal() {
        if (props.schedulerEnabled()) runAsync("preopen-final", capture::capturePreOpen);
    }

    @Scheduled(cron = "10 16-59 9 * * MON-FRI", zone = "${nse.zone}")
    void liveShortlist() {
        if (!props.schedulerEnabled()) {
            return;
        }
        int minute = LocalTime.now(props.zoneId()).getMinute();
        runAsync("shortlist", () -> {
            captureShortlistIntraday();
            if (minute == 16) autoPaper.enter("C1", false);
            if (minute == 20) autoPaper.enter("C5", false);
            autoPaper.monitor(false);
        });
    }

    /** After the shortlist window, keep the 1-minute data of open auto positions fresh and apply the exit rules. */
    @Scheduled(cron = "20 * 10-15 * * MON-FRI", zone = "${nse.zone}")
    void autoPaperMonitor() {
        if (props.schedulerEnabled() && props.autoPaperEnabled()) runAsync("auto-monitor", () -> autoPaper.monitor(true));
    }

    @Scheduled(cron = "10 30 9 * * MON-FRI", zone = "${nse.zone}")
    void movers15() {
        if (props.schedulerEnabled()) runAsync("movers-t15", () -> capture.captureMovers(CaptureService.SLOT_T15));
    }

    @Scheduled(cron = "10 45 9 * * MON-FRI", zone = "${nse.zone}")
    void movers30() {
        if (props.schedulerEnabled()) runAsync("movers-t30", () -> capture.captureMovers(CaptureService.SLOT_T30));
    }

    @Scheduled(cron = "0 45 15 * * MON-FRI", zone = "${nse.zone}")
    void allIntradayEod() {
        if (props.schedulerEnabled()) runAsync("intraday-all", this::captureAllIntraday);
    }

    @Scheduled(cron = "0 5 16 * * MON-FRI", zone = "${nse.zone}")
    void moversEod() {
        if (props.schedulerEnabled()) runAsync("movers-eod", () -> capture.captureMovers(CaptureService.SLOT_EOD));
    }

    @Scheduled(cron = "0 15 16 * * MON-FRI", zone = "${nse.zone}")
    void syncDatabase() {
        if (props.schedulerEnabled()) runAsync("db-sync", () -> dbSync.syncDay(capture.today()));
    }

    @Scheduled(cron = "0 0 19 * * MON-FRI", zone = "${nse.zone}")
    void dailyBars() {
        if (props.schedulerEnabled()) backfill.start(10);
    }

    // ------------------------------------------------------------------ start-up catch-up

    @Override
    public void run(ApplicationArguments args) {
        if (!props.startupCapture()) {
            return;
        }
        runAsync("startup", this::startupCapture);
    }

    private void startupCapture() {
        LocalDateTime now = LocalDateTime.now(props.zoneId());
        LocalTime t = now.toLocalTime();
        boolean weekday = now.getDayOfWeek() != DayOfWeek.SATURDAY && now.getDayOfWeek() != DayOfWeek.SUNDAY;
        boolean marketHours = weekday && !t.isBefore(LocalTime.of(9, 15)) && t.isBefore(LocalTime.of(16, 0));

        capture.capturePreOpen();
        captureShortlistIntraday();

        if (weekday && between(t, 9, 30, 9, 44)) {
            capture.captureMovers(CaptureService.SLOT_T15);
        } else if (weekday && between(t, 9, 45, 9, 59)) {
            capture.captureMovers(CaptureService.SLOT_T30);
        } else if (marketHours) {
            capture.captureMovers(CaptureService.SLOT_LIVE);
        } else {
            capture.captureMovers(CaptureService.SLOT_EOD);
        }

        if (!marketHours) {
            Optional<LocalDate> date = analysis.latestDate();
            Optional<PreOpenSnapshot> snap = date.flatMap(analysis::preOpen);
            if (snap.isPresent() && analysis.intradayCount(date.get()) < snap.get().rows().size() * 0.8) {
                captureAllIntraday();
            }
        }
        dbSync.syncAll();
        autoPaper.closeStale();
        if (historyDb.counts().barDays() < 200) {
            backfill.start(props.backfillDays());
        } else {
            backfill.start(10);
        }
    }

    private static boolean between(LocalTime t, int h1, int m1, int h2, int m2) {
        return !t.isBefore(LocalTime.of(h1, m1)) && !t.isAfter(LocalTime.of(h2, m2));
    }
}
