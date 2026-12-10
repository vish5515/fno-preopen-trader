package com.vishwas.fnotrader.service;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vishwas.fnotrader.config.NseProperties;
import com.vishwas.fnotrader.nse.NseClient;
import com.vishwas.fnotrader.store.HistoryDb;
import com.vishwas.fnotrader.store.HistoryDb.DailyBar;

/**
 * Loads the daily bhavcopy (open/high/low/close/volume/delivery of every stock) that NSE publishes after each
 * session, keeps the F&amp;O stocks and stores them in the history database. This gives the prediction model years
 * of gap/continuation behaviour from the first day, without waiting for live captures to accumulate.
 */
@Service
public class BackfillService {

    public record Progress(boolean running, int done, int total, String message) {
    }

    private static final Logger log = LoggerFactory.getLogger(BackfillService.class);
    private static final DateTimeFormatter FILE_DATE = DateTimeFormatter.ofPattern("ddMMyyyy");
    private static final DateTimeFormatter CSV_DATE = DateTimeFormatter.ofPattern("dd-MMM-yyyy", Locale.ENGLISH);

    private final NseClient nse;
    private final HistoryDb db;
    private final NseProperties props;
    private final ObjectMapper mapper;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "nse-backfill");
        t.setDaemon(true);
        return t;
    });
    private volatile Progress progress = new Progress(false, 0, 0, "Not started");

    public BackfillService(NseClient nse, HistoryDb db, NseProperties props, ObjectMapper mapper) {
        this.nse = nse;
        this.db = db;
        this.props = props;
        this.mapper = mapper;
    }

    public Progress progress() {
        return progress;
    }

    public synchronized boolean start(int days) {
        if (progress.running()) {
            return false;
        }
        progress = new Progress(true, 0, 0, "Preparing...");
        worker.submit(() -> run(days));
        return true;
    }

    private void run(int days) {
        try {
            Set<String> symbols = fnoSymbols();
            LocalDate today = LocalDate.now(props.zoneId());
            Set<LocalDate> checked = db.checkedDates();
            List<LocalDate> todo = new ArrayList<>();
            for (LocalDate d = today.minusDays(days); !d.isAfter(today); d = d.plusDays(1)) {
                if (d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY && !checked.contains(d)) {
                    todo.add(d);
                }
            }
            int loaded = 0;
            int done = 0;
            for (LocalDate d : todo) {
                waitOutMorningWindow();
                progress = new Progress(true, done, todo.size(), "Loading " + d);
                Optional<String> csv = nse.getOptional(props.archiveUrl() + "/products/content/sec_bhavdata_full_"
                        + FILE_DATE.format(d) + ".csv");
                if (csv.isPresent()) {
                    List<DailyBar> bars = parse(csv.get(), symbols);
                    if (!bars.isEmpty()) {
                        db.mergeBars(bars);
                        db.markChecked(d, bars.size());
                        loaded++;
                    }
                } else if (d.isBefore(today.minusDays(2))) {
                    db.markChecked(d, 0); // market holiday
                }
                done++;
            }
            progress = new Progress(false, done, todo.size(), loaded == 0 && todo.isEmpty() ? "History is up to date."
                    : "Done: " + loaded + " trading day(s) loaded for " + symbols.size() + " F&O stocks.");
            log.info(progress.message());
        } catch (Exception e) {
            log.error("History backfill failed", e);
            progress = new Progress(false, progress.done(), progress.total(), "FAILED: " + e.getMessage());
        }
    }

    /** Stay out of the way of the live morning captures (09:00-10:00 IST). */
    private void waitOutMorningWindow() throws InterruptedException {
        while (true) {
            LocalDateTime now = LocalDateTime.now(props.zoneId());
            boolean weekday = now.getDayOfWeek() != DayOfWeek.SATURDAY && now.getDayOfWeek() != DayOfWeek.SUNDAY;
            LocalTime t = now.toLocalTime();
            if (!(weekday && !t.isBefore(LocalTime.of(9, 0)) && t.isBefore(LocalTime.of(10, 0)))) {
                return;
            }
            progress = new Progress(true, progress.done(), progress.total(), "Paused until 10:00 (live capture window)");
            Thread.sleep(30_000);
        }
    }

    private Set<String> fnoSymbols() throws Exception {
        Set<String> out = new HashSet<>();
        JsonNode root = mapper.readTree(nse.get("/api/underlying-information", "/market-data/equity-derivatives-watch"));
        for (JsonNode n : root.path("data").path("UnderlyingList")) {
            out.add(n.path("symbol").asText());
        }
        if (out.isEmpty()) {
            throw new IllegalStateException("Could not read the F&O stock list from NSE");
        }
        return out;
    }

    static List<DailyBar> parse(String csv, Set<String> symbols) {
        List<DailyBar> out = new ArrayList<>();
        String[] lines = csv.split("\\r?\\n");
        for (int i = 1; i < lines.length; i++) {
            String[] c = lines[i].split(",");
            if (c.length < 15 || !"EQ".equals(c[1].trim()) || !symbols.contains(c[0].trim())) {
                continue;
            }
            try {
                out.add(new DailyBar(LocalDate.parse(c[2].trim(), CSV_DATE), c[0].trim(), num(c[3]), num(c[4]),
                        num(c[5]), num(c[6]), num(c[8]), (long) num(c[10]), num(c[11]), num(c[14])));
            } catch (RuntimeException e) {
                // malformed row - skip
            }
        }
        return out;
    }

    private static double num(String s) {
        String t = s.trim().replace("\"", "");
        return t.isEmpty() || "-".equals(t) ? 0 : Double.parseDouble(t);
    }
}
