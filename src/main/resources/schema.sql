CREATE TABLE IF NOT EXISTS daily_bar (
    trade_date DATE NOT NULL, symbol VARCHAR(40) NOT NULL,
    prev_close DOUBLE, open DOUBLE, high DOUBLE, low DOUBLE, close DOUBLE,
    volume BIGINT, turnover_lacs DOUBLE, deliv_pct DOUBLE,
    PRIMARY KEY (trade_date, symbol));

CREATE TABLE IF NOT EXISTS bar_day_checked (trade_date DATE PRIMARY KEY, rows_loaded INT);

CREATE TABLE IF NOT EXISTS preopen (
    trade_date DATE NOT NULL, symbol VARCHAR(40) NOT NULL,
    prev_close DOUBLE, iep DOUBLE, change_val DOUBLE, p_change DOUBLE, final_qty BIGINT,
    turnover DOUBLE, market_cap DOUBLE, buy_qty BIGINT, sell_qty BIGINT, imbalance DOUBLE,
    PRIMARY KEY (trade_date, symbol));

CREATE TABLE IF NOT EXISTS mover (
    trade_date DATE NOT NULL, slot VARCHAR(8) NOT NULL, side VARCHAR(6) NOT NULL, rank_no INT NOT NULL,
    symbol VARCHAR(40), ltp DOUBLE, p_change DOUBLE, open DOUBLE, high DOUBLE, low DOUBLE, prev_close DOUBLE,
    volume VARCHAR(30), turnover VARCHAR(30),
    PRIMARY KEY (trade_date, slot, side, rank_no));

CREATE TABLE IF NOT EXISTS minute_bar (
    trade_date DATE NOT NULL, symbol VARCHAR(40) NOT NULL, hhmm VARCHAR(5) NOT NULL,
    open DOUBLE, high DOUBLE, low DOUBLE, close DOUBLE,
    PRIMARY KEY (trade_date, symbol, hhmm));

CREATE TABLE IF NOT EXISTS day_stock (
    trade_date DATE NOT NULL, symbol VARCHAR(40) NOT NULL, bucket VARCHAR(8), pre_pct DOUBLE, imbalance DOUBLE,
    prev_close DOUBLE, iep DOUBLE, open_p DOUBLE, high_p DOUBLE, low_p DOUBLE, close_p DOUBLE, day_pct DOUBLE,
    close_vs_iep DOUBLE, pct_above DOUBLE, pct_below DOUBLE, first_dir VARCHAR(6), first_agrees BOOLEAN,
    verdict VARCHAR(16), trade_slot VARCHAR(6), trade_pnl DOUBLE,
    PRIMARY KEY (trade_date, symbol));

CREATE TABLE IF NOT EXISTS lot_size (symbol VARCHAR(40) PRIMARY KEY, lot INT);

CREATE TABLE IF NOT EXISTS paper_trade (
    id BIGINT AUTO_INCREMENT PRIMARY KEY, created_at TIMESTAMP, trade_mode VARCHAR(8), status VARCHAR(8),
    trade_date DATE, symbol VARCHAR(40), instrument VARCHAR(4), act VARCHAR(4), strike DOUBLE, expiry VARCHAR(12),
    lots INT, lot_size INT, entry_time VARCHAR(8), entry_spot DOUBLE, entry_premium DOUBLE, entry_src VARCHAR(8),
    exit_time VARCHAR(8), exit_spot DOUBLE, exit_premium DOUBLE, exit_reason VARCHAR(16),
    pnl_rs DOUBLE, pnl_pct DOUBLE, notes VARCHAR(400));
