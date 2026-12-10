package com.vishwas.fnotrader.model;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

/** Data carriers shared by the NSE readers, the file store, the strategy engine and the REST API. */
public final class Models {

    private Models() {
    }

    public record PreOpenRow(String symbol, double prevClose, double iep, double change, double pChange,
                             long finalQty, double turnover, double marketCap, double yearHigh, double yearLow,
                             long totalBuyQty, long totalSellQty, double imbalancePct, String updatedAt) {
    }

    public record PreOpenSnapshot(LocalDate tradeDate, LocalDateTime fetchedAt, String dataTime,
                                  List<PreOpenRow> rows) {
    }

    public record MoverRow(int rank, String symbol, double open, double high, double low, double ltp,
                           double prevClose, double pChange, String volume, String turnover,
                           double nearWkHigh, double nearWkLow) {
    }

    public record MoverSnapshot(LocalDate tradeDate, String slot, LocalDateTime fetchedAt, String dataTime,
                                List<MoverRow> gainers, List<MoverRow> losers) {
    }

    /** Raw NSE intraday series: one price per minute (phase PO = pre-open, NM = normal, IC = closing). */
    public record IntradaySeries(LocalDate tradeDate, String symbol, LocalDateTime fetchedAt, double closePrice,
                                 long[] ts, double[] prices, String phases) {

        public List<IntradayPoint> toPoints() {
            List<IntradayPoint> out = new ArrayList<>(ts.length);
            for (int i = 0; i < ts.length; i++) {
                // NSE publishes the exchange wall-clock time as if it were UTC
                LocalDateTime t = LocalDateTime.ofEpochSecond(ts[i] / 1000, 0, java.time.ZoneOffset.UTC);
                out.add(new IntradayPoint(t, prices[i], phases.charAt(i)));
            }
            return out;
        }
    }

    public record IntradayPoint(LocalDateTime time, double price, char phase) {
    }

    public record Candle(String time, double open, double high, double low, double close) {

        public static boolean green(Candle c) {
            return c.close > c.open;
        }

        public static boolean red(Candle c) {
            return c.close < c.open;
        }

        public static LocalTime start(Candle c) {
            return LocalTime.parse(c.time);
        }
    }

    public record TradeSetup(String symbol, int rank, String bias, double preOpenPct, double iep, double prevClose,
                             double imbalancePct, String slot, String status, String reason, String side,
                             String entryTime, Double entryPrice, Double stopPrice, Double riskPct,
                             String exitTime, Double exitPrice, String exitReason, Double pnlPct,
                             Double maxRunUpPct, Double maxDrawdownPct, Integer candlesHeld,
                             Candle firstCandle, String firstCandleDir) {
    }

    public record Verdict(String symbol, String bucket, double preOpenPct, double prevClose, double iep,
                          double open, double high, double low, double close, double dayPct, double closeVsIepPct,
                          double pctMinutesAbovePrev, double pctMinutesBelowPrev, String highTime, String lowTime,
                          String firstCandleDir, boolean firstCandleAgrees, String verdict,
                          Double tradePnlPct, String tradeSlot) {
    }

    public record StatusInfo(String now, boolean weekday, List<String> storedDates, String latestDate,
                             boolean hasPreOpen, List<String> moverSlots, int intradayCount, List<String> log) {
    }
}
