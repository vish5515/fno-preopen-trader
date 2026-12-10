package com.vishwas.fnotrader.service;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedDeque;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vishwas.fnotrader.config.NseProperties;
import com.vishwas.fnotrader.model.Models.IntradaySeries;
import com.vishwas.fnotrader.model.Models.MoverRow;
import com.vishwas.fnotrader.model.Models.MoverSnapshot;
import com.vishwas.fnotrader.model.Models.PreOpenRow;
import com.vishwas.fnotrader.model.Models.PreOpenSnapshot;
import com.vishwas.fnotrader.nse.NseClient;
import com.vishwas.fnotrader.store.DataStore;
import com.vishwas.fnotrader.store.SymbolFiles;

/** Reads the NSE endpoints and persists what they return. */
@Service
public class CaptureService {

    public static final String SLOT_T15 = "T15";
    public static final String SLOT_T30 = "T30";
    public static final String SLOT_EOD = "EOD";
    public static final String SLOT_LIVE = "LIVE";
    public static final List<String> SLOTS = List.of(SLOT_T15, SLOT_T30, SLOT_EOD, SLOT_LIVE);

    private static final Logger log = LoggerFactory.getLogger(CaptureService.class);
    private static final DateTimeFormatter NSE_TIME =
            DateTimeFormatter.ofPattern("dd-MMM-yyyy HH:mm:ss", Locale.ENGLISH);
    private static final String PREOPEN_REFERER = "/market-data/pre-open-market-cm-and-emerge-market";
    private static final String MOVERS_REFERER = "/market-data/top-gainers-losers";

    private final NseClient nse;
    private final DataStore store;
    private final ObjectMapper mapper;
    private final NseProperties props;
    private final ConcurrentLinkedDeque<String> activity = new ConcurrentLinkedDeque<>();

    public CaptureService(NseClient nse, DataStore store, ObjectMapper mapper, NseProperties props) {
        this.nse = nse;
        this.store = store;
        this.mapper = mapper;
        this.props = props;
    }

    public LocalDate today() {
        return LocalDate.now(props.zoneId());
    }

    public List<String> recentActivity() {
        return new ArrayList<>(activity);
    }

    // ------------------------------------------------------------------ pre-open

    /** Downloads the F&amp;O pre-open table (JSON for parsing + the same CSV the NSE page offers). */
    public synchronized String capturePreOpen() {
        try {
            JsonNode root = mapper.readTree(nse.get("/api/market-data-pre-open?key=FO", PREOPEN_REFERER));
            List<PreOpenRow> rows = new ArrayList<>();
            String dataTime = root.path("timestamp").asText("");
            for (JsonNode n : root.path("data")) {
                JsonNode m = n.path("metadata");
                JsonNode d = n.path("detail").path("preOpenMarket");
                long buy = d.path("totalBuyQuantity").asLong();
                long sell = d.path("totalSellQuantity").asLong();
                double imbalance = buy + sell == 0 ? 0 : round2((buy - sell) * 100.0 / (buy + sell));
                String updated = d.path("lastUpdateTime").asText("");
                if (dataTime.isBlank()) {
                    dataTime = updated;
                }
                rows.add(new PreOpenRow(m.path("symbol").asText(), m.path("previousClose").asDouble(),
                        m.path("iep").asDouble(), m.path("change").asDouble(), m.path("pChange").asDouble(),
                        m.path("finalQuantity").asLong(), m.path("totalTurnover").asDouble(),
                        m.path("marketCap").asDouble(), m.path("yearHigh").asDouble(), m.path("yearLow").asDouble(),
                        buy, sell, imbalance, updated));
            }
            if (rows.isEmpty()) {
                return note("Pre-open: NSE returned no rows (market may be closed).");
            }
            rows.sort(Comparator.comparing(PreOpenRow::symbol));
            LocalDate dataDate = parseDate(dataTime).orElse(today());
            if (!canWrite(dataDate, store.exists(dataDate, "preopen.json"))) {
                return note("Pre-open: skipped, data is dated " + dataDate + " which is already stored.");
            }
            PreOpenSnapshot snap = new PreOpenSnapshot(dataDate, LocalDateTime.now(props.zoneId()), dataTime, rows);
            store.writeJson(dataDate, "preopen.json", snap);
            try {
                String csv = nse.get("/api/market-data-pre-open?key=FO&csv=true", PREOPEN_REFERER);
                store.writeText(dataDate, "preopen-fo.csv", csv);
            } catch (RuntimeException e) {
                log.warn("Pre-open CSV download failed, JSON snapshot is stored: {}", e.toString());
            }
            return note("Pre-open: stored " + rows.size() + " F&O securities for " + dataDate + " (" + dataTime + ").");
        } catch (Exception e) {
            return note("Pre-open capture FAILED: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ gainers / losers

    public synchronized String captureMovers(String slot) {
        if (!SLOTS.contains(slot)) {
            return note("Unknown movers slot " + slot);
        }
        try {
            String[] ts = new String[1];
            List<MoverRow> gainers = readMovers("gainers", ts);
            List<MoverRow> losers = readMovers("loosers", ts);
            if (gainers.isEmpty() && losers.isEmpty()) {
                return note("Movers " + slot + ": NSE returned no rows.");
            }
            LocalDate dataDate = parseDate(ts[0]).orElse(today());
            String file = "movers-" + slot + ".json";
            if (!canWrite(dataDate, store.exists(dataDate, file))) {
                return note("Movers " + slot + ": skipped, data is dated " + dataDate + " and already stored.");
            }
            store.writeJson(dataDate, file, new MoverSnapshot(dataDate, slot, LocalDateTime.now(props.zoneId()),
                    ts[0], gainers, losers));
            return note("Movers " + slot + ": stored " + gainers.size() + " gainers / " + losers.size()
                    + " losers for " + dataDate + " (" + ts[0] + ").");
        } catch (Exception e) {
            return note("Movers " + slot + " capture FAILED: " + e.getMessage());
        }
    }

    private List<MoverRow> readMovers(String kind, String[] timestampOut) throws Exception {
        JsonNode fo = mapper.readTree(nse.get("/api/live-analysis-variations?index=" + kind, MOVERS_REFERER))
                .path("FOSec");
        timestampOut[0] = fo.path("timestamp").asText("");
        List<MoverRow> rows = new ArrayList<>();
        int rank = 1;
        for (JsonNode n : fo.path("data")) {
            rows.add(new MoverRow(rank++, n.path("symbol").asText(), n.path("open_price").asDouble(),
                    n.path("high_price").asDouble(), n.path("low_price").asDouble(), n.path("ltp").asDouble(),
                    n.path("prev_price").asDouble(), n.path("perChange").asDouble(),
                    n.path("trade_quantity").asText(), n.path("turnover").asText(),
                    n.path("nearWKH").asDouble(), n.path("nearWKL").asDouble()));
        }
        return rows;
    }

    // ------------------------------------------------------------------ intraday minute data

    public synchronized String captureIntraday(List<String> symbols, String label) {
        int stored = 0;
        int failed = 0;
        for (String symbol : symbols) {
            try {
                if (fetchSeries(symbol)) {
                    stored++;
                }
            } catch (Exception e) {
                failed++;
                log.warn("Intraday {} failed: {}", symbol, e.toString());
            }
        }
        return note("Intraday (" + label + "): stored " + stored + " of " + symbols.size() + " series"
                + (failed > 0 ? ", " + failed + " failed" : "") + ".");
    }

    private boolean fetchSeries(String symbol) throws Exception {
        String id = URLEncoder.encode(symbol + "EQN", StandardCharsets.UTF_8);
        String referer = "/get-quotes/equity?symbol=" + URLEncoder.encode(symbol, StandardCharsets.UTF_8);
        JsonNode root = mapper.readTree(nse.get("/api/chart-databyindex-dynamic?index=" + id + "&type=symbol", referer));
        JsonNode g = root.path("grapthData");
        int n = g.size();
        if (n == 0) {
            return false;
        }
        long[] ts = new long[n];
        double[] prices = new double[n];
        StringBuilder phases = new StringBuilder(n);
        LocalDate date = null;
        for (int i = 0; i < n; i++) {
            JsonNode p = g.get(i);
            ts[i] = p.get(0).asLong();
            prices[i] = p.get(1).asDouble();
            String ph = p.path(2).asText("");
            phases.append(ph.isEmpty() ? '?' : ph.charAt(0));
            if (date == null && "NM".equals(ph)) {
                date = LocalDateTime.ofEpochSecond(ts[i] / 1000, 0, java.time.ZoneOffset.UTC).toLocalDate();
            }
        }
        if (date == null) {
            date = LocalDateTime.ofEpochSecond(ts[0] / 1000, 0, java.time.ZoneOffset.UTC).toLocalDate();
        }
        String file = "intraday/" + SymbolFiles.encode(symbol) + ".json";
        Optional<IntradaySeries> old = store.readJson(date, file, IntradaySeries.class);
        if (old.isPresent() && old.get().ts().length > n) {
            return false;
        }
        store.writeJson(date, file, new IntradaySeries(date, symbol, LocalDateTime.now(props.zoneId()),
                root.path("closePrice").asDouble(), ts, prices, phases.toString()));
        return true;
    }

    // ------------------------------------------------------------------ helpers

    /** Today's data may always be written; older data only when we do not hold it yet (never overwrite history). */
    private boolean canWrite(LocalDate dataDate, boolean exists) {
        return !exists || !dataDate.isBefore(today());
    }

    private Optional<LocalDate> parseDate(String nseTime) {
        try {
            return Optional.of(LocalDateTime.parse(nseTime, NSE_TIME).toLocalDate());
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private String note(String message) {
        String line = LocalTime.now(props.zoneId()).withNano(0) + "  " + message;
        activity.addFirst(line);
        while (activity.size() > 60) {
            activity.removeLast();
        }
        log.info(message);
        return message;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
