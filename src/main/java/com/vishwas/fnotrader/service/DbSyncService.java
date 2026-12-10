package com.vishwas.fnotrader.service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.vishwas.fnotrader.config.NseProperties;
import com.vishwas.fnotrader.model.Models.Candle;
import com.vishwas.fnotrader.model.Models.IntradaySeries;
import com.vishwas.fnotrader.model.Models.MoverSnapshot;
import com.vishwas.fnotrader.model.Models.PreOpenRow;
import com.vishwas.fnotrader.model.Models.PreOpenSnapshot;
import com.vishwas.fnotrader.model.Models.Verdict;
import com.vishwas.fnotrader.store.DataStore;
import com.vishwas.fnotrader.store.HistoryDb;
import com.vishwas.fnotrader.store.HistoryDb.DayStock;

/** Copies the captured day files into the history database (idempotent, safe to repeat). */
@Service
public class DbSyncService {

    private static final Logger log = LoggerFactory.getLogger(DbSyncService.class);
    private static final int MINUTE_BARS_KEPT = 60;

    private final DataStore store;
    private final AnalysisService analysis;
    private final HistoryDb db;
    private final NseProperties props;

    public DbSyncService(DataStore store, AnalysisService analysis, HistoryDb db, NseProperties props) {
        this.store = store;
        this.analysis = analysis;
        this.db = db;
        this.props = props;
    }

    public synchronized String syncAll() {
        LocalDate today = LocalDate.now(props.zoneId());
        int days = 0;
        for (LocalDate d : store.dates()) {
            boolean closedDay = d.isBefore(today);
            if (closedDay && db.dayStockExists(d)) {
                continue;
            }
            syncDay(d);
            days++;
        }
        String msg = "DB sync: " + days + " day(s) written to the history database.";
        log.info(msg);
        return msg;
    }

    public synchronized String syncDay(LocalDate date) {
        Optional<PreOpenSnapshot> pre = analysis.preOpen(date);
        pre.ifPresent(p -> db.mergePreOpen(date, p.rows()));
        for (MoverSnapshot m : analysis.movers(date).values()) {
            db.mergeMovers(date, m.slot(), "GAIN", m.gainers());
            db.mergeMovers(date, m.slot(), "LOSE", m.losers());
        }
        int series = 0;
        for (String symbol : store.intradaySymbols(date)) {
            Optional<IntradaySeries> s = analysis.series(date, symbol);
            if (s.isEmpty()) {
                continue;
            }
            List<Candle> candles = CandleBuilder.build(s.get());
            if (!candles.isEmpty()) {
                db.mergeMinuteBars(date, symbol, candles.subList(0, Math.min(MINUTE_BARS_KEPT, candles.size())));
                series++;
            }
        }
        int summary = 0;
        LocalDateTime now = LocalDateTime.now(props.zoneId());
        boolean dayFinished = date.isBefore(now.toLocalDate()) || now.toLocalTime().isAfter(LocalTime.of(15, 35));
        if (pre.isPresent() && series > 0 && dayFinished) {
            Map<String, PreOpenRow> preMap = new HashMap<>();
            pre.get().rows().forEach(r -> preMap.put(r.symbol(), r));
            List<DayStock> rows = new ArrayList<>();
            for (Verdict v : analysis.analysis(date).rows()) {
                PreOpenRow p = preMap.get(v.symbol());
                rows.add(new DayStock(date, v.symbol(), v.bucket(), v.preOpenPct(), p == null ? 0 : p.imbalancePct(),
                        v.prevClose(), v.iep(), v.open(), v.high(), v.low(), v.close(), v.dayPct(),
                        v.closeVsIepPct(), v.pctMinutesAbovePrev(), v.pctMinutesBelowPrev(), v.firstCandleDir(),
                        v.firstCandleAgrees(), v.verdict(), v.tradeSlot(), v.tradePnlPct()));
            }
            db.mergeDayStocks(rows);
            summary = rows.size();
        }
        String msg = "DB sync " + date + ": " + pre.map(p -> p.rows().size()).orElse(0) + " pre-open rows, " + series
                + " minute series, " + summary + " day summaries.";
        log.info(msg);
        return msg;
    }
}
