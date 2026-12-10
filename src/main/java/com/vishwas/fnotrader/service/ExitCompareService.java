package com.vishwas.fnotrader.service;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import com.vishwas.fnotrader.service.PaperService.StrategyRow;
import com.vishwas.fnotrader.service.PaperService.StrategySummary;
import com.vishwas.fnotrader.service.PicksService.Pick;
import com.vishwas.fnotrader.service.PicksService.PickStage;
import com.vishwas.fnotrader.service.StrategyEngine.ExitSpec;

/** Runs the same day through every exit rule so they can be compared side by side. */
@Service
public class ExitCompareService {

    public record Group(int trades, int wins, double winRatePct, double totalRs, double avgRs, double bestRs,
                        double worstRs, double avgStockPct, double avgHoldMin) {
    }

    public record VariantResult(String key, String label, Group all, Group top3) {
    }

    public record TopTrade(String symbol, String side, int rank, double score, Map<String, String> exitByVariant,
                           Map<String, Double> rsByVariant) {
    }

    public record Comparison(String date, List<VariantResult> variants, List<TopTrade> topTrades, List<String> notes) {
    }

    private static final Map<String, ExitSpec> VARIANTS = new LinkedHashMap<>();

    static {
        VARIANTS.put("REV", ExitSpec.REVERSAL);
        VARIANTS.put("E9_1", new ExitSpec("EMA", 9, 1));
        VARIANTS.put("E20_1", new ExitSpec("EMA", 20, 1));
        VARIANTS.put("E9_5", new ExitSpec("EMA", 9, 5));
        VARIANTS.put("E20_5", new ExitSpec("EMA", 20, 5));
    }

    private final PaperService paper;
    private final PicksService picks;

    public ExitCompareService(PaperService paper, PicksService picks) {
        this.paper = paper;
        this.picks = picks;
    }

    public Comparison compare(LocalDate date, int topPerSide, Double slPct, Double tpPct) {
        Optional<PickStage> c1 = picks.picks(date).stages().stream().filter(s -> s.stage().equals("C1")).findFirst();
        List<Pick> top = new ArrayList<>();
        c1.ifPresent(s -> {
            s.longs().stream().limit(topPerSide).forEach(top::add);
            s.shorts().stream().limit(topPerSide).forEach(top::add);
        });
        Set<String> topSymbols = top.stream().map(Pick::symbol).collect(Collectors.toSet());

        List<VariantResult> results = new ArrayList<>();
        Map<String, Map<String, StrategyRow>> bySymbol = new LinkedHashMap<>();
        for (Map.Entry<String, ExitSpec> v : VARIANTS.entrySet()) {
            StrategySummary s = paper.strategyTest(date, slPct, tpPct, v.getValue());
            List<StrategyRow> topRows = s.rows().stream().filter(r -> topSymbols.contains(r.symbol()) && "09:16".equals(r.slot()))
                    .toList();
            results.add(new VariantResult(v.getKey(), v.getValue().label(), group(s.rows()), group(topRows)));
            for (StrategyRow r : topRows) {
                bySymbol.computeIfAbsent(r.symbol(), k -> new LinkedHashMap<>()).put(v.getKey(), r);
            }
        }
        List<TopTrade> topTrades = new ArrayList<>();
        for (Pick p : top) {
            Map<String, StrategyRow> rows = bySymbol.getOrDefault(p.symbol(), Map.of());
            Map<String, String> exits = new LinkedHashMap<>();
            Map<String, Double> rs = new LinkedHashMap<>();
            for (String key : VARIANTS.keySet()) {
                StrategyRow r = rows.get(key);
                exits.put(key, r == null ? "-" : r.exitTime() + " " + r.exitReason());
                rs.put(key, r == null ? null : r.pnlRs());
            }
            topTrades.add(new TopTrade(p.symbol(), p.side(), p.rank(), p.score(), exits, rs));
        }
        List<String> notes = new ArrayList<>();
        notes.add("One day of 1-minute data is a very small sample - these numbers show how the rules behave, not what to expect.");
        notes.add("Each trade is one lot of an ATM option bought at the strategy entry; premiums are Black-Scholes estimates "
                + "and exits happen when the stock hits the strategy stop, the exit rule, or 15:15. No costs.");
        notes.add("EMA is seeded from the first candle, so early EMA values (first 10-20 minutes) are rough.");
        notes.add("Top picks = the best " + topPerSide + " LONG and " + topPerSide + " SHORT of the 09:16 list, ranked with history "
                + "known before that day only.");
        return new Comparison(date.toString(), results, topTrades, notes);
    }

    private static Group group(List<StrategyRow> rows) {
        if (rows.isEmpty()) {
            return new Group(0, 0, 0, 0, 0, 0, 0, 0, 0);
        }
        int wins = (int) rows.stream().filter(r -> r.pnlRs() > 0).count();
        double total = rows.stream().mapToDouble(StrategyRow::pnlRs).sum();
        double hold = rows.stream().mapToDouble(r -> minutes(r.exitTime()) - minutes(r.slot())).average().orElse(0);
        return new Group(rows.size(), wins, round(wins * 100.0 / rows.size()), round(total), round(total / rows.size()),
                rows.stream().mapToDouble(StrategyRow::pnlRs).max().orElse(0),
                rows.stream().mapToDouble(StrategyRow::pnlRs).min().orElse(0),
                round(rows.stream().mapToDouble(StrategyRow::spotPnlPct).average().orElse(0)), round(hold));
    }

    private static double minutes(String hhmm) {
        LocalTime t = LocalTime.parse(hhmm);
        return t.getHour() * 60 + t.getMinute();
    }

    private static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
