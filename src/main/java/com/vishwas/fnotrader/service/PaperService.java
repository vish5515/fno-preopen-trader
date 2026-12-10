package com.vishwas.fnotrader.service;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vishwas.fnotrader.config.NseProperties;
import com.vishwas.fnotrader.model.Models.Candle;
import com.vishwas.fnotrader.model.Models.IntradaySeries;
import com.vishwas.fnotrader.model.Models.TradeSetup;
import com.vishwas.fnotrader.nse.NseClient;
import com.vishwas.fnotrader.store.HistoryDb;

/**
 * Dummy (paper) call/put trading to test the strategy. Past days are replayed on the stored 1-minute prices with
 * Black-Scholes premiums; live positions use the real option-chain prices from NSE while the market is open.
 * Nothing here places real orders.
 */
@Service
public class PaperService {

    public record SimRequest(String date, String symbol, String instrument, String action, Integer lots,
                             String entryTime, String exitMode, String exitTime, Double strike, Double slPct,
                             Double tpPct, Double ivPct, Boolean save, Integer emaPeriod, Integer emaTf) {
    }

    public record Step(String time, double spot, double premium, double pnlRs) {
    }

    public record SimResult(String date, String symbol, String instrument, String action, double strike, String expiry,
                            int lotSize, int lots, double ivPct, String entryTime, double entrySpot,
                            double entryPremium, double entryDelta, String exitTime, double exitSpot,
                            double exitPremium, String exitReason, double pnlRs, double pnlPct, double capitalRs,
                            double maxProfitRs, double maxLossRs, List<Step> steps, List<String> notes, Long savedId) {
    }

    public record StrategyRow(String symbol, String bias, String slot, String optionSide, double strike,
                              double entrySpot, double entryPremium, String exitTime, double exitSpot,
                              double exitPremium, String exitReason, double spotPnlPct, double pnlRs, double pnlPct,
                              int lotSize) {
    }

    public record StrategySummary(String date, int trades, int wins, int losses, double winRatePct, double totalRs,
                                  double avgRs, double bestRs, double worstRs, double avgCapitalRs, String exitLabel,
                                  List<StrategyRow> rows, List<String> notes) {
    }

    public record LiveOpen(String symbol, String instrument, String action, Integer lots, Double strike) {
    }

    public record TradeRow(long id, String createdAt, String mode, String status, String date, String symbol,
                           String instrument, String action, double strike, String expiry, int lots, int lotSize,
                           String entryTime, double entrySpot, double entryPremium, String entrySrc, String exitTime,
                           Double exitSpot, Double exitPremium, String exitReason, Double pnlRs, Double pnlPct,
                           String notes) {
    }

    public record LivePos(TradeRow trade, double spot, double mark, double pnlRs, double pnlPct, String src) {
    }

    private record Quote(double spot, double bid, double ask, double last, double strike, String expiry, boolean real) {
    }

    private static final DateTimeFormatter NSE_DATE = DateTimeFormatter.ofPattern("dd-MMM-yyyy", Locale.ENGLISH);
    private static final String CHAIN_REFERER = "/option-chain";
    private final java.util.Map<String, String> expiryCache = new java.util.concurrent.ConcurrentHashMap<>();

    private final AnalysisService analysis;
    private final PredictionService prediction;
    private final LotSizes lotSizes;
    private final HistoryDb db;
    private final NseClient nse;
    private final ObjectMapper mapper;
    private final NseProperties props;

    public PaperService(AnalysisService analysis, PredictionService prediction, LotSizes lotSizes, HistoryDb db,
                        NseClient nse, ObjectMapper mapper, NseProperties props) {
        this.analysis = analysis;
        this.prediction = prediction;
        this.lotSizes = lotSizes;
        this.db = db;
        this.nse = nse;
        this.mapper = mapper;
        this.props = props;
    }

    // ------------------------------------------------------------------ replay simulation

    public SimResult simulate(SimRequest req) {
        LocalDate date = analysis.resolve(req.date());
        String symbol = require(req.symbol(), "Symbol is required").trim().toUpperCase();
        boolean call = "CALL".equalsIgnoreCase(req.instrument());
        if (!call && !"PUT".equalsIgnoreCase(req.instrument())) {
            throw new IllegalArgumentException("Instrument must be CALL or PUT");
        }
        boolean buy = !"SELL".equalsIgnoreCase(req.action());
        int lots = req.lots() == null || req.lots() < 1 ? 1 : req.lots();
        String entryTime = req.entryTime() == null || req.entryTime().isBlank() ? "09:16" : req.entryTime().trim();
        String mode = req.exitMode() == null ? "REVERSAL" : req.exitMode().toUpperCase();
        StrategyEngine.ExitSpec emaSpec = StrategyEngine.ExitSpec.of("EMA", req.emaPeriod(), req.emaTf(),
                new StrategyEngine.ExitSpec("EMA", props.emaPeriod(), props.emaTf()));
        double sl = req.slPct() == null ? 0 : req.slPct();
        double tp = req.tpPct() == null ? 0 : req.tpPct();

        IntradaySeries series = analysis.series(date, symbol).orElseThrow(() -> new IllegalArgumentException(
                "No 1-minute data stored for " + symbol + " on " + date));
        List<Candle> all = CandleBuilder.build(series);
        List<Candle> candles = all.subList(0, analysis.completeCount(date, all));
        int i0 = indexOfLabel(candles, entryTime);
        if (i0 < 0) {
            throw new IllegalArgumentException("No candle closes at " + entryTime + " for " + symbol + " on " + date);
        }
        double sigma = req.ivPct() != null && req.ivPct() > 0 ? req.ivPct() / 100.0 : prediction.annualVolatility(symbol, date);
        double spot0 = candles.get(i0).close();
        double strike = req.strike() != null && req.strike() > 0 ? req.strike() : OptionModel.atmStrike(spot0);
        LocalDate expiry = OptionModel.nextExpiry(date);
        int lotSize = lotSizes.lot(symbol);
        List<String> notes = new ArrayList<>();
        if (lotSize <= 0) {
            lotSize = 1;
            notes.add("Lot size of " + symbol + " not found - P&L is shown per 1 share.");
        }
        notes.add("Premiums are Black-Scholes estimates (volatility " + round(sigma * 100) + "%, rate "
                + round(props.riskFree() * 100) + "%, expiry " + expiry + "); NSE publishes no historical option prices, so "
                + "real fills will differ.");
        int qty = lots * lotSize;
        int sign = buy ? 1 : -1;
        LocalDateTime t0 = date.atTime(LocalTime.parse(entryTime));
        double prem0 = OptionModel.price(call, spot0, strike, OptionModel.yearsToExpiry(t0, expiry), sigma, props.riskFree());
        double delta0 = OptionModel.delta(call, spot0, strike, OptionModel.yearsToExpiry(t0, expiry), sigma, props.riskFree());

        List<Step> steps = new ArrayList<>();
        steps.add(new Step(entryTime, spot0, prem0, 0));
        boolean bullish = call == buy;
        double[] emaArr = "EMA".equals(mode) ? Ema.series(candles, emaSpec.period(), emaSpec.tf()) : null;
        double exitPrem = prem0;
        double exitSpot = spot0;
        String exitLabel = entryTime;
        String reason = "END_OF_DATA";
        double maxProfit = 0;
        double maxLoss = 0;
        int against = 0;
        LocalTime fixedExit = "FIXED_TIME".equals(mode) && req.exitTime() != null && !req.exitTime().isBlank()
                ? LocalTime.parse(req.exitTime().trim()) : null;
        for (int j = i0 + 1; j < candles.size(); j++) {
            Candle c = candles.get(j);
            LocalTime label = Candle.start(c).plusMinutes(1);
            LocalDateTime when = date.atTime(label);
            double years = OptionModel.yearsToExpiry(when, expiry);
            double pHigh = OptionModel.price(call, c.high(), strike, years, sigma, props.riskFree());
            double pLow = OptionModel.price(call, c.low(), strike, years, sigma, props.riskFree());
            double pMax = Math.max(pHigh, pLow);
            double pMin = Math.min(pHigh, pLow);
            double adverse = buy ? pMin : pMax;
            double favourable = buy ? pMax : pMin;
            double close = OptionModel.price(call, c.close(), strike, years, sigma, props.riskFree());
            maxProfit = Math.max(maxProfit, sign * (favourable - prem0) * qty);
            maxLoss = Math.min(maxLoss, sign * (adverse - prem0) * qty);

            double slLevel = buy ? prem0 * (1 - sl / 100) : prem0 * (1 + sl / 100);
            double tpLevel = buy ? prem0 * (1 + tp / 100) : prem0 * (1 - tp / 100);
            boolean slHit = sl > 0 && (buy ? adverse <= slLevel : adverse >= slLevel);
            boolean tpHit = tp > 0 && (buy ? favourable >= tpLevel : favourable <= tpLevel);
            boolean squareOff = !label.isBefore(props.squareOff());
            against = (bullish ? Candle.red(c) : Candle.green(c)) ? against + 1 : 0;

            String why = null;
            double px = close;
            if (slHit) {
                why = "STOP_LOSS";
                px = slLevel;
            } else if (tpHit) {
                why = "TARGET";
                px = tpLevel;
            } else if ("REVERSAL".equals(mode) && against >= props.reversalCandles()) {
                why = "REVERSAL";
            } else if (emaArr != null && !Double.isNaN(emaArr[j]) && (bullish ? c.close() < emaArr[j] : c.close() > emaArr[j])) {
                why = "EMA_EXIT";
            } else if (fixedExit != null && !label.isBefore(fixedExit)) {
                why = "TIME_EXIT";
            } else if (squareOff) {
                why = "SQUARE_OFF";
            }
            steps.add(new Step(label.toString(), c.close(), why == null ? close : px, sign * ((why == null ? close : px) - prem0) * qty));
            exitPrem = why == null ? close : px;
            exitSpot = c.close();
            exitLabel = label.toString();
            if (why != null) {
                reason = why;
                break;
            }
        }
        double pnl = sign * (exitPrem - prem0) * qty;
        double capital = prem0 * qty;
        SimResult res = new SimResult(date.toString(), symbol, call ? "CALL" : "PUT", buy ? "BUY" : "SELL", strike,
                expiry.toString(), lotSize, lots, round(sigma * 100), entryTime, spot0, prem0, round(delta0), exitLabel,
                exitSpot, exitPrem, reason, round(pnl), round(pnl / capital * 100), round(capital), round(maxProfit),
                round(maxLoss), steps, notes, null);
        if (Boolean.TRUE.equals(req.save())) {
            long id = insert("REPLAY", "CLOSED", res);
            return new SimResult(res.date(), res.symbol(), res.instrument(), res.action(), res.strike(), res.expiry(),
                    res.lotSize(), res.lots(), res.ivPct(), res.entryTime(), res.entrySpot(), res.entryPremium(),
                    res.entryDelta(), res.exitTime(), res.exitSpot(), res.exitPremium(), res.exitReason(), res.pnlRs(),
                    res.pnlPct(), res.capitalRs(), res.maxProfitRs(), res.maxLossRs(), res.steps(), res.notes(), id);
        }
        return res;
    }

    private static int indexOfLabel(List<Candle> candles, String label) {
        LocalTime t = LocalTime.parse(label);
        for (int i = 0; i < candles.size(); i++) {
            if (Candle.start(candles.get(i)).plusMinutes(1).equals(t)) {
                return i;
            }
        }
        return -1;
    }

    // ------------------------------------------------------------------ the strategy on options

    /** Runs every trade the opening-candle strategy took that day as a bought ATM call (long) / put (short). */
    public StrategySummary strategyTest(LocalDate date, Double slPct, Double tpPct) {
        return strategyTest(date, slPct, tpPct, analysis.defaultExit());
    }

    public StrategySummary strategyTest(LocalDate date, Double slPct, Double tpPct, StrategyEngine.ExitSpec exit) {
        List<StrategyRow> rows = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        for (TradeSetup t : analysis.setups(date, exit).setups()) {
            if (!"TRIGGERED".equals(t.status()) || t.exitTime() == null) {
                continue;
            }
            boolean longSide = "BUY".equals(t.side());
            try {
                SimResult r = simulate(new SimRequest(date.toString(), t.symbol(), longSide ? "CALL" : "PUT", "BUY", 1,
                        t.slot(), "FIXED_TIME", t.exitTime(), null, slPct, tpPct, null, false, null, null));
                rows.add(new StrategyRow(t.symbol(), t.bias(), t.slot(), r.instrument(), r.strike(), r.entrySpot(),
                        r.entryPremium(), r.exitTime(), r.exitSpot(), r.exitPremium(), r.exitReason(), t.pnlPct(),
                        r.pnlRs(), r.pnlPct(), r.lotSize()));
            } catch (IllegalArgumentException e) {
                notes.add(t.symbol() + ": " + e.getMessage());
            }
        }
        rows.sort(Comparator.comparingDouble(StrategyRow::pnlRs).reversed());
        int wins = (int) rows.stream().filter(r -> r.pnlRs() > 0).count();
        int losses = (int) rows.stream().filter(r -> r.pnlRs() < 0).count();
        double total = rows.stream().mapToDouble(StrategyRow::pnlRs).sum();
        double capital = rows.stream().mapToDouble(r -> r.entryPremium() * r.lotSize()).average().orElse(0);
        notes.add("One lot per trade, option bought at the strategy's entry candle close and sold when the strategy exits "
                + "(reversal / stop / square-off). Premiums are modelled, brokerage and taxes are not included.");
        return new StrategySummary(date.toString(), rows.size(), wins, losses,
                rows.isEmpty() ? 0 : round(wins * 100.0 / rows.size()), round(total),
                rows.isEmpty() ? 0 : round(total / rows.size()),
                rows.stream().mapToDouble(StrategyRow::pnlRs).max().orElse(0),
                rows.stream().mapToDouble(StrategyRow::pnlRs).min().orElse(0), round(capital), exit.label(), rows, notes);
    }

    // ------------------------------------------------------------------ live paper positions

    public TradeRow openLive(LiveOpen req) {
        return open(req, "LIVE", null);
    }

    /** Opens a paper position at the real option price; {@code mode} is LIVE (manual) or AUTO (auto paper-trader). */
    public TradeRow open(LiveOpen req, String mode, String note) {
        String symbol = require(req.symbol(), "Symbol is required").trim().toUpperCase();
        boolean call = "CALL".equalsIgnoreCase(req.instrument());
        boolean buy = !"SELL".equalsIgnoreCase(req.action());
        int lots = req.lots() == null || req.lots() < 1 ? 1 : req.lots();
        Quote q = quote(symbol, call, req.strike(), null);
        int lotSize = lotSizes.lot(symbol);
        double premium;
        boolean real = q.real();
        premium = buy ? (q.ask() > 0 ? q.ask() : q.last()) : (q.bid() > 0 ? q.bid() : q.last());
        List<String> notes = new ArrayList<>();
        if (note != null) {
            notes.add(note);
        }
        if (premium <= 0) {
            real = false;
        }
        if (!real) {
            premium = modelPremium(symbol, call, q.spot(), q.strike(), LocalDate.parse(q.expiry()));
            notes.add("No live option price - modelled premium used.");
        }
        if (lotSize <= 0) {
            lotSize = 1;
            notes.add("Lot size unknown - 1 share.");
        }
        LocalDateTime now = LocalDateTime.now(props.zoneId());
        SimResult r = new SimResult(now.toLocalDate().toString(), symbol, call ? "CALL" : "PUT", buy ? "BUY" : "SELL",
                q.strike(), q.expiry(), lotSize, lots, 0, now.toLocalTime().withNano(0).toString(), q.spot(), premium,
                0, null, 0, 0, "OPEN", 0, 0, premium * lots * lotSize, 0, 0, List.of(), notes, null);
        long id = insertLive(r, real ? "NSE" : "MODEL", mode);
        return trade(id).orElseThrow();
    }

    public List<LivePos> positions() {
        List<LivePos> out = new ArrayList<>();
        for (TradeRow t : journal()) {
            if (!"OPEN".equals(t.status())) {
                continue;
            }
            out.add(mark(t));
        }
        return out;
    }

    private final java.util.Map<Long, Object[]> markCache = new java.util.concurrent.ConcurrentHashMap<>();

    /** Mark-to-market with a short cache so screens refreshing every few seconds do not flood NSE. */
    public LivePos markOf(TradeRow t) {
        Object[] hit = markCache.get(t.id());
        if (hit != null && System.currentTimeMillis() - (Long) hit[0] < 20_000) {
            return (LivePos) hit[1];
        }
        LivePos p = mark(t);
        markCache.put(t.id(), new Object[] {System.currentTimeMillis(), p});
        return p;
    }

    public TradeRow closeLive(long id) {
        return close(id, "MANUAL");
    }

    public TradeRow close(long id, String reason) {
        TradeRow t = trade(id).orElseThrow(() -> new IllegalArgumentException("Trade not found: " + id));
        if (!"OPEN".equals(t.status())) {
            throw new IllegalArgumentException("Trade " + id + " is already closed");
        }
        LivePos p = mark(t);
        db.jdbc().update("UPDATE paper_trade SET status='CLOSED', exit_time=?, exit_spot=?, exit_premium=?, "
                + "exit_reason=?, pnl_rs=?, pnl_pct=? WHERE id=?",
                LocalTime.now(props.zoneId()).withNano(0).toString(), p.spot(), p.mark(), reason, p.pnlRs(), p.pnlPct(), id);
        return trade(id).orElseThrow();
    }

    /** Closes a position that could not be managed (e.g. the application was stopped): flat, no P&L. */
    public void closeUnmanaged(long id, String reason) {
        db.jdbc().update("UPDATE paper_trade SET status='CLOSED', exit_time=entry_time, exit_spot=entry_spot, "
                + "exit_premium=entry_premium, exit_reason=?, pnl_rs=0, pnl_pct=0 WHERE id=? AND status='OPEN'", reason, id);
    }

    private LivePos mark(TradeRow t) {
        boolean call = "CALL".equals(t.instrument());
        boolean buy = "BUY".equals(t.action());
        int sign = buy ? 1 : -1;
        double spot = t.entrySpot();
        double mark = t.entryPremium();
        String src = "ENTRY";
        try {
            Quote q = quote(t.symbol(), call, t.strike(), t.expiry());
            spot = q.spot();
            double side = buy ? q.bid() : q.ask();
            double px = side > 0 ? side : q.last();
            if (px > 0) {
                mark = px;
                src = "NSE";
            } else {
                mark = modelPremium(t.symbol(), call, spot, t.strike(), LocalDate.parse(t.expiry()));
                src = "MODEL";
            }
        } catch (RuntimeException e) {
            src = "STALE";
        }
        double pnl = sign * (mark - t.entryPremium()) * t.lots() * t.lotSize();
        double cap = t.entryPremium() * t.lots() * t.lotSize();
        return new LivePos(t, spot, mark, round(pnl), cap == 0 ? 0 : round(pnl / cap * 100), src);
    }

    private double modelPremium(String symbol, boolean call, double spot, double strike, LocalDate expiry) {
        return OptionModel.price(call, spot, strike, OptionModel.yearsToExpiry(LocalDateTime.now(props.zoneId()), expiry),
                prediction.annualVolatility(symbol), props.riskFree());
    }

    /** Reads the live option chain: spot plus bid/ask/last of the requested (or at-the-money) strike. */
    private Quote quote(String symbol, boolean call, Double strikeReq, String expiryReq) {
        try {
            String expiry = expiryReq;
            if (expiry == null) {
                LocalDate today = LocalDate.now(props.zoneId());
                String cacheKey = symbol + "|" + today;
                expiry = expiryCache.get(cacheKey);
            }
            if (expiry == null) {
                JsonNode info = mapper.readTree(nse.get("/api/option-chain-contract-info?symbol=" + enc(symbol), CHAIN_REFERER));
                LocalDate today = LocalDate.now(props.zoneId());
                for (JsonNode e : info.path("expiryDates")) {
                    if (!LocalDate.parse(e.asText(), NSE_DATE).isBefore(today)) {
                        expiry = LocalDate.parse(e.asText(), NSE_DATE).toString();
                        break;
                    }
                }
                if (expiry == null) {
                    throw new IllegalArgumentException("No open expiry found for " + symbol + " (is it an F&O stock?)");
                }
                expiryCache.put(symbol + "|" + today, expiry);
            }
            String nseExpiry = LocalDate.parse(expiry).format(NSE_DATE);
            JsonNode chain = mapper.readTree(nse.get("/api/option-chain-v3?type=Equity&symbol=" + enc(symbol) + "&expiry="
                    + nseExpiry, CHAIN_REFERER)).path("records");
            double spot = chain.path("underlyingValue").asDouble();
            if (spot <= 0) {
                throw new IllegalArgumentException("NSE returned no underlying price for " + symbol + " (market closed?)");
            }
            double strike = strikeReq != null && strikeReq > 0 ? strikeReq : nearestStrike(chain, spot);
            double bid = 0;
            double ask = 0;
            double last = 0;
            for (JsonNode n : chain.path("data")) {
                JsonNode leg = n.path(call ? "CE" : "PE");
                if (leg.path("strikePrice").asDouble() == strike) {
                    bid = leg.path("buyPrice1").asDouble();
                    ask = leg.path("sellPrice1").asDouble();
                    last = leg.path("lastPrice").asDouble();
                    break;
                }
            }
            return new Quote(spot, bid, ask, last, strike, expiry, last > 0 || bid > 0 || ask > 0);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Could not read option chain: " + e.getMessage(), e);
        }
    }
    private static double nearestStrike(JsonNode chain, double spot) {
        double best = OptionModel.atmStrike(spot);
        double bestDist = Double.MAX_VALUE;
        for (JsonNode n : chain.path("data")) {
            for (String leg : new String[] {"CE", "PE"}) {
                double k = n.path(leg).path("strikePrice").asDouble();
                if (k > 0 && Math.abs(k - spot) < bestDist) {
                    bestDist = Math.abs(k - spot);
                    best = k;
                }
            }
        }
        return best;
    }

    // ------------------------------------------------------------------ journal

    public List<TradeRow> journal() {
        return db.jdbc().query("SELECT * FROM paper_trade ORDER BY id DESC", ROW);
    }

    public Optional<TradeRow> trade(long id) {
        return db.jdbc().query("SELECT * FROM paper_trade WHERE id = ?", ROW, id).stream().findFirst();
    }

    public void delete(long id) {
        db.jdbc().update("DELETE FROM paper_trade WHERE id = ?", id);
    }

    private long insert(String mode, String status, SimResult r) {
        KeyHolder kh = new GeneratedKeyHolder();
        db.jdbc().update(con -> {
            var ps = con.prepareStatement("INSERT INTO paper_trade (created_at, trade_mode, status, trade_date, symbol, "
                    + "instrument, act, strike, expiry, lots, lot_size, entry_time, entry_spot, entry_premium, entry_src, "
                    + "exit_time, exit_spot, exit_premium, exit_reason, pnl_rs, pnl_pct, notes) "
                    + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", new String[] {"ID"});
            int i = 1;
            ps.setTimestamp(i++, Timestamp.valueOf(LocalDateTime.now(props.zoneId())));
            ps.setString(i++, mode);
            ps.setString(i++, status);
            ps.setObject(i++, LocalDate.parse(r.date()));
            ps.setString(i++, r.symbol());
            ps.setString(i++, r.instrument());
            ps.setString(i++, r.action());
            ps.setDouble(i++, r.strike());
            ps.setString(i++, r.expiry());
            ps.setInt(i++, r.lots());
            ps.setInt(i++, r.lotSize());
            ps.setString(i++, r.entryTime());
            ps.setDouble(i++, r.entrySpot());
            ps.setDouble(i++, r.entryPremium());
            ps.setString(i++, "MODEL");
            ps.setString(i++, r.exitTime());
            ps.setDouble(i++, r.exitSpot());
            ps.setDouble(i++, r.exitPremium());
            ps.setString(i++, r.exitReason());
            ps.setDouble(i++, r.pnlRs());
            ps.setDouble(i++, r.pnlPct());
            ps.setString(i, String.join(" ", r.notes()).substring(0, Math.min(390, String.join(" ", r.notes()).length())));
            return ps;
        }, kh);
        return kh.getKey().longValue();
    }

    private long insertLive(SimResult r, String src, String mode) {
        KeyHolder kh = new GeneratedKeyHolder();
        db.jdbc().update(con -> {
            var ps = con.prepareStatement("INSERT INTO paper_trade (created_at, trade_mode, status, trade_date, symbol, "
                    + "instrument, act, strike, expiry, lots, lot_size, entry_time, entry_spot, entry_premium, entry_src, notes) "
                    + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", new String[] {"ID"});
            int i = 1;
            ps.setTimestamp(i++, Timestamp.valueOf(LocalDateTime.now(props.zoneId())));
            ps.setString(i++, mode);
            ps.setString(i++, "OPEN");
            ps.setObject(i++, LocalDate.parse(r.date()));
            ps.setString(i++, r.symbol());
            ps.setString(i++, r.instrument());
            ps.setString(i++, r.action());
            ps.setDouble(i++, r.strike());
            ps.setString(i++, r.expiry());
            ps.setInt(i++, r.lots());
            ps.setInt(i++, r.lotSize());
            ps.setString(i++, r.entryTime());
            ps.setDouble(i++, r.entrySpot());
            ps.setDouble(i++, r.entryPremium());
            ps.setString(i++, src);
            ps.setString(i, String.join(" ", r.notes()));
            return ps;
        }, kh);
        return kh.getKey().longValue();
    }

    private static final RowMapper<TradeRow> ROW = (rs, n) -> new TradeRow(rs.getLong("id"),
            rs.getTimestamp("created_at").toLocalDateTime().withNano(0).toString(), rs.getString("trade_mode"),
            rs.getString("status"), rs.getDate("trade_date").toString(), rs.getString("symbol"),
            rs.getString("instrument"), rs.getString("act"), rs.getDouble("strike"), rs.getString("expiry"),
            rs.getInt("lots"), rs.getInt("lot_size"), rs.getString("entry_time"), rs.getDouble("entry_spot"),
            rs.getDouble("entry_premium"), rs.getString("entry_src"), rs.getString("exit_time"),
            (Double) rs.getObject("exit_spot"), (Double) rs.getObject("exit_premium"), rs.getString("exit_reason"),
            (Double) rs.getObject("pnl_rs"), (Double) rs.getObject("pnl_pct"), rs.getString("notes"));

    private static String enc(String s) {
        return java.net.URLEncoder.encode(s, java.nio.charset.StandardCharsets.UTF_8);
    }

    private static String require(String v, String message) {
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException(message);
        }
        return v;
    }

    private static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
