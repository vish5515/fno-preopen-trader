package com.vishwas.fnotrader.service;

import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.vishwas.fnotrader.config.NseProperties;
import com.vishwas.fnotrader.nse.NseClient;
import com.vishwas.fnotrader.store.HistoryDb;

/** F&amp;O lot sizes from NSE's published lot file, cached in the database. */
@Component
public class LotSizes {

    private static final Logger log = LoggerFactory.getLogger(LotSizes.class);

    private final NseClient nse;
    private final HistoryDb db;
    private final NseProperties props;
    private volatile Map<String, Integer> lots;

    public LotSizes(NseClient nse, HistoryDb db, NseProperties props) {
        this.nse = nse;
        this.db = db;
        this.props = props;
    }

    /** Lot size of the current-month contract, or 0 when unknown. */
    public synchronized int lot(String symbol) {
        if (lots == null) {
            lots = db.loadLots();
        }
        if (lots.isEmpty()) {
            refresh();
        }
        return lots.getOrDefault(symbol, 0);
    }

    public synchronized void refresh() {
        try {
            String csv = nse.getOptional(props.archiveUrl() + "/content/fo/fo_mktlots.csv").orElse("");
            Map<String, Integer> parsed = new LinkedHashMap<>();
            String[] lines = csv.split("\\r?\\n");
            for (int i = 1; i < lines.length; i++) {
                String[] c = lines[i].split(",");
                if (c.length < 3) {
                    continue;
                }
                try {
                    parsed.put(c[1].trim(), Integer.parseInt(c[2].trim()));
                } catch (NumberFormatException ignored) {
                    // blank lot cell
                }
            }
            if (!parsed.isEmpty()) {
                db.replaceLots(parsed);
                lots = parsed;
                log.info("Loaded {} F&O lot sizes", parsed.size());
            }
        } catch (RuntimeException e) {
            log.warn("Lot size download failed: {}", e.toString());
            if (lots == null) {
                lots = new LinkedHashMap<>();
            }
        }
    }
}
