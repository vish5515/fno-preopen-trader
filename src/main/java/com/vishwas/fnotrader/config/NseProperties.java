package com.vishwas.fnotrader.config;

import java.time.LocalTime;
import java.time.ZoneId;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "nse")
public record NseProperties(
        @DefaultValue("https://www.nseindia.in") String baseUrl,
        @DefaultValue("./data") String dataDir,
        @DefaultValue("Asia/Kolkata") String zone,
        @DefaultValue("true") boolean startupCapture,
        @DefaultValue("true") boolean schedulerEnabled,
        @DefaultValue("400") int requestDelayMs,
        @DefaultValue("15") int shortlistSize,
        @DefaultValue("0.30") double minGapPct,
        @DefaultValue("0.80") double sustainRatio,
        @DefaultValue("0.25") double minStopPct,
        @DefaultValue("1") int reversalCandles,
        @DefaultValue("15:15") String squareOffTime,
        @DefaultValue("https://nsearchives.nseindia.com") String archiveUrl,
        @DefaultValue("400") int backfillDays,
        @DefaultValue("5") int picksCount,
        @DefaultValue("1.5") double targetR,
        @DefaultValue("0.30") double ivDefault,
        @DefaultValue("0.07") double riskFree,
        @DefaultValue("true") boolean autoPaperEnabled,
        @DefaultValue("1") int autoPaperLots,
        @DefaultValue("REVERSAL") String exitMode,
        @DefaultValue("9") int emaPeriod,
        @DefaultValue("1") int emaTf,
        @DefaultValue("EMA") String autoPaperExit,
        @DefaultValue("9") int autoPaperEmaPeriod,
        @DefaultValue("1") int autoPaperEmaTf) {

    public ZoneId zoneId() {
        return ZoneId.of(zone);
    }

    public LocalTime squareOff() {
        return LocalTime.parse(squareOffTime);
    }
}
