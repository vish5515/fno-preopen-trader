package com.vishwas.fnotrader.service;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.TemporalAdjusters;

/** Black-Scholes premium estimate used wherever NSE has no real option price (replays of past days). */
public final class OptionModel {

    private static final LocalTime EXPIRY_TIME = LocalTime.of(15, 30);

    private OptionModel() {
    }

    /** Monthly stock-option expiry = last Tuesday of the month (rolls to next month once passed). */
    public static LocalDate nextExpiry(LocalDate date) {
        LocalDate e = date.with(TemporalAdjusters.lastInMonth(DayOfWeek.TUESDAY));
        return date.isAfter(e) ? date.plusMonths(1).with(TemporalAdjusters.lastInMonth(DayOfWeek.TUESDAY)) : e;
    }

    public static double strikeStep(double spot) {
        if (spot < 100) return 2.5;
        if (spot < 250) return 5;
        if (spot < 2000) return 10;
        if (spot < 5000) return 20;
        if (spot < 10000) return 50;
        return 100;
    }

    public static double atmStrike(double spot) {
        double step = strikeStep(spot);
        return Math.round(spot / step) * step;
    }

    public static double yearsToExpiry(LocalDateTime now, LocalDate expiry) {
        long minutes = Duration.between(now, expiry.atTime(EXPIRY_TIME)).toMinutes();
        return Math.max(minutes, 1) / (365.0 * 24 * 60);
    }

    public static double price(boolean call, double spot, double strike, double years, double sigma, double rate) {
        double sd = sigma * Math.sqrt(years);
        double d1 = (Math.log(spot / strike) + (rate + sigma * sigma / 2) * years) / sd;
        double d2 = d1 - sd;
        double disc = Math.exp(-rate * years);
        double p = call ? spot * cdf(d1) - strike * disc * cdf(d2) : strike * disc * cdf(-d2) - spot * cdf(-d1);
        return Math.round(Math.max(0.05, Math.round(p / 0.05) * 0.05) * 100.0) / 100.0;
    }

    public static double delta(boolean call, double spot, double strike, double years, double sigma, double rate) {
        double sd = sigma * Math.sqrt(years);
        double d1 = (Math.log(spot / strike) + (rate + sigma * sigma / 2) * years) / sd;
        return call ? cdf(d1) : cdf(d1) - 1;
    }

    /** Standard normal CDF (Abramowitz-Stegun 7.1.26 erf approximation). */
    static double cdf(double x) {
        double t = 1 / (1 + 0.3275911 * Math.abs(x) / Math.sqrt(2));
        double poly = ((((1.061405429 * t - 1.453152027) * t) + 1.421413741) * t - 0.284496736) * t + 0.254829592;
        double erf = 1 - poly * t * Math.exp(-x * x / 2);
        return x >= 0 ? 0.5 * (1 + erf) : 0.5 * (1 - erf);
    }
}
