package com.vishwas.fnotrader.store;

import java.sql.Date;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.vishwas.fnotrader.model.Models.Candle;
import com.vishwas.fnotrader.model.Models.MoverRow;
import com.vishwas.fnotrader.model.Models.PreOpenRow;

/** Everything that lives in the H2 history database. */
@Repository
public class HistoryDb {

    public record DailyBar(LocalDate date, String symbol, double prevClose, double open, double high, double low,
                           double close, long volume, double turnoverLacs, double delivPct) {
    }

    public record DayStock(LocalDate date, String symbol, String bucket, double prePct, double imbalance,
                           double prevClose, double iep, double open, double high, double low, double close,
                           double dayPct, double closeVsIep, double pctAbove, double pctBelow, String firstDir,
                           boolean firstAgrees, String verdict, String tradeSlot, Double tradePnl) {
    }

    public record DbCounts(int barDays, long barRows, String firstBar, String lastBar, int preopenDays,
                           int minuteDays, int dayStockDays, int paperTrades) {
    }

    private final JdbcTemplate jdbc;

    public HistoryDb(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public JdbcTemplate jdbc() {
        return jdbc;
    }

    // ------------------------------------------------------------------ daily bars

    public void mergeBars(List<DailyBar> bars) {
        jdbc.batchUpdate("MERGE INTO daily_bar (trade_date, symbol, prev_close, open, high, low, close, volume, "
                + "turnover_lacs, deliv_pct) KEY (trade_date, symbol) VALUES (?,?,?,?,?,?,?,?,?,?)", bars, 500,
                (ps, b) -> {
                    ps.setObject(1, b.date());
                    ps.setString(2, b.symbol());
                    ps.setDouble(3, b.prevClose());
                    ps.setDouble(4, b.open());
                    ps.setDouble(5, b.high());
                    ps.setDouble(6, b.low());
                    ps.setDouble(7, b.close());
                    ps.setLong(8, b.volume());
                    ps.setDouble(9, b.turnoverLacs());
                    ps.setDouble(10, b.delivPct());
                });
    }

    public void markChecked(LocalDate date, int rows) {
        jdbc.update("MERGE INTO bar_day_checked (trade_date, rows_loaded) KEY (trade_date) VALUES (?,?)", date, rows);
    }

    public Set<LocalDate> checkedDates() {
        return new HashSet<>(jdbc.query("SELECT trade_date FROM bar_day_checked",
                (rs, i) -> rs.getDate(1).toLocalDate()));
    }

    public Map<String, List<DailyBar>> loadBars() {
        Map<String, List<DailyBar>> out = new LinkedHashMap<>();
        jdbc.query("SELECT trade_date, symbol, prev_close, open, high, low, close, volume, turnover_lacs, deliv_pct "
                + "FROM daily_bar ORDER BY symbol, trade_date", rs -> {
                    DailyBar b = new DailyBar(rs.getDate(1).toLocalDate(), rs.getString(2), rs.getDouble(3),
                            rs.getDouble(4), rs.getDouble(5), rs.getDouble(6), rs.getDouble(7), rs.getLong(8),
                            rs.getDouble(9), rs.getDouble(10));
                    out.computeIfAbsent(b.symbol(), k -> new ArrayList<>()).add(b);
                });
        return out;
    }

    /** Cheap fingerprint used to know when cached statistics must be rebuilt. */
    public String barStamp() {
        return jdbc.queryForObject("SELECT COUNT(*) || '|' || COALESCE(CAST(MAX(trade_date) AS VARCHAR), '') FROM daily_bar",
                String.class);
    }

    // ------------------------------------------------------------------ pre-open / movers / minutes / day summary

    public void mergePreOpen(LocalDate date, List<PreOpenRow> rows) {
        jdbc.batchUpdate("MERGE INTO preopen (trade_date, symbol, prev_close, iep, change_val, p_change, final_qty, "
                + "turnover, market_cap, buy_qty, sell_qty, imbalance) KEY (trade_date, symbol) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?)", rows, 300, (ps, r) -> {
                    ps.setObject(1, date);
                    ps.setString(2, r.symbol());
                    ps.setDouble(3, r.prevClose());
                    ps.setDouble(4, r.iep());
                    ps.setDouble(5, r.change());
                    ps.setDouble(6, r.pChange());
                    ps.setLong(7, r.finalQty());
                    ps.setDouble(8, r.turnover());
                    ps.setDouble(9, r.marketCap());
                    ps.setLong(10, r.totalBuyQty());
                    ps.setLong(11, r.totalSellQty());
                    ps.setDouble(12, r.imbalancePct());
                });
    }

    public void mergeMovers(LocalDate date, String slot, String side, List<MoverRow> rows) {
        jdbc.batchUpdate("MERGE INTO mover (trade_date, slot, side, rank_no, symbol, ltp, p_change, open, high, low, "
                + "prev_close, volume, turnover) KEY (trade_date, slot, side, rank_no) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                rows, 100, (ps, r) -> {
                    ps.setObject(1, date);
                    ps.setString(2, slot);
                    ps.setString(3, side);
                    ps.setInt(4, r.rank());
                    ps.setString(5, r.symbol());
                    ps.setDouble(6, r.ltp());
                    ps.setDouble(7, r.pChange());
                    ps.setDouble(8, r.open());
                    ps.setDouble(9, r.high());
                    ps.setDouble(10, r.low());
                    ps.setDouble(11, r.prevClose());
                    ps.setString(12, r.volume());
                    ps.setString(13, r.turnover());
                });
    }

    public void mergeMinuteBars(LocalDate date, String symbol, List<Candle> candles) {
        jdbc.batchUpdate("MERGE INTO minute_bar (trade_date, symbol, hhmm, open, high, low, close) "
                + "KEY (trade_date, symbol, hhmm) VALUES (?,?,?,?,?,?,?)", candles, 200, (ps, c) -> {
                    ps.setObject(1, date);
                    ps.setString(2, symbol);
                    ps.setString(3, c.time());
                    ps.setDouble(4, c.open());
                    ps.setDouble(5, c.high());
                    ps.setDouble(6, c.low());
                    ps.setDouble(7, c.close());
                });
    }

    public void mergeDayStocks(List<DayStock> rows) {
        jdbc.batchUpdate("MERGE INTO day_stock (trade_date, symbol, bucket, pre_pct, imbalance, prev_close, iep, "
                + "open_p, high_p, low_p, close_p, day_pct, close_vs_iep, pct_above, pct_below, first_dir, "
                + "first_agrees, verdict, trade_slot, trade_pnl) KEY (trade_date, symbol) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", rows, 300, (ps, d) -> {
                    ps.setObject(1, d.date());
                    ps.setString(2, d.symbol());
                    ps.setString(3, d.bucket());
                    ps.setDouble(4, d.prePct());
                    ps.setDouble(5, d.imbalance());
                    ps.setDouble(6, d.prevClose());
                    ps.setDouble(7, d.iep());
                    ps.setDouble(8, d.open());
                    ps.setDouble(9, d.high());
                    ps.setDouble(10, d.low());
                    ps.setDouble(11, d.close());
                    ps.setDouble(12, d.dayPct());
                    ps.setDouble(13, d.closeVsIep());
                    ps.setDouble(14, d.pctAbove());
                    ps.setDouble(15, d.pctBelow());
                    ps.setString(16, d.firstDir());
                    ps.setBoolean(17, d.firstAgrees());
                    ps.setString(18, d.verdict());
                    ps.setString(19, d.tradeSlot());
                    ps.setObject(20, d.tradePnl());
                });
    }

    public boolean dayStockExists(LocalDate date) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM day_stock WHERE trade_date = ?", Integer.class, date);
        return n != null && n > 0;
    }

    /** [gainer/loser days, sustained days] for one stock from the real pre-open + minute history before {@code asOf}. */
    public int[] realSustain(String symbol, LocalDate asOf) {
        return jdbc.queryForObject("SELECT COUNT(*), COALESCE(SUM(CASE WHEN verdict IN ('STAYED_HIGH','STAYED_LOW') "
                + "THEN 1 ELSE 0 END), 0) FROM day_stock WHERE symbol = ? AND bucket IN ('GAINER','LOSER') AND trade_date < ?",
                (rs, i) -> new int[] {rs.getInt(1), rs.getInt(2)}, symbol, asOf);
    }

    // ------------------------------------------------------------------ lots

    public Map<String, Integer> loadLots() {
        Map<String, Integer> out = new LinkedHashMap<>();
        jdbc.query("SELECT symbol, lot FROM lot_size", rs -> {
            out.put(rs.getString(1), rs.getInt(2));
        });
        return out;
    }

    public void replaceLots(Map<String, Integer> lots) {
        jdbc.update("DELETE FROM lot_size");
        jdbc.batchUpdate("INSERT INTO lot_size (symbol, lot) VALUES (?,?)", new ArrayList<>(lots.entrySet()), 300,
                (ps, e) -> {
                    ps.setString(1, e.getKey());
                    ps.setInt(2, e.getValue());
                });
    }

    // ------------------------------------------------------------------ status

    public DbCounts counts() {
        Date first = jdbc.queryForObject("SELECT MIN(trade_date) FROM daily_bar", Date.class);
        Date last = jdbc.queryForObject("SELECT MAX(trade_date) FROM daily_bar", Date.class);
        return new DbCounts(count("SELECT COUNT(DISTINCT trade_date) FROM daily_bar"),
                count("SELECT COUNT(*) FROM daily_bar"), first == null ? null : first.toString(),
                last == null ? null : last.toString(), count("SELECT COUNT(DISTINCT trade_date) FROM preopen"),
                count("SELECT COUNT(DISTINCT trade_date) FROM minute_bar"),
                count("SELECT COUNT(DISTINCT trade_date) FROM day_stock"), count("SELECT COUNT(*) FROM paper_trade"));
    }

    private int count(String sql) {
        Integer n = jdbc.queryForObject(sql, Integer.class);
        return n == null ? 0 : n;
    }
}
