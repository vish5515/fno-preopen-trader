# F&O Pre-Open Trader – Design

Spring Boot 3.4 / Java 21 application with a built-in HTML + CSS + JavaScript dashboard (no Node build, one jar).
No AI is used: everything is read from the public NSE website endpoints and processed with fixed rules.

## 1. Why plain HTML/JS inside Spring Boot (not Angular)

* The UI is read-only tables, filters and two SVG charts – no forms, routing guards or module federation needed.
* One `mvn package` produces one jar; no `npm install`, no separate frontend module to keep in sync.
* The UI only talks to `/api/**`, so it can be replaced by an Angular app later without touching the backend.

## 2. Data sources (all verified against nseindia.in)

| Purpose | Endpoint | Notes |
|---|---|---|
| Pre-open, F&O filter | `/api/market-data-pre-open?key=FO` | IEP, change, buy/sell quantities (parsed) |
| Pre-open CSV (the page's *Download* button) | `/api/market-data-pre-open?key=FO&csv=true` | stored unchanged as `preopen-fo.csv` |
| F&O gainers / losers | `/api/live-analysis-variations?index=gainers` / `loosers` → `FOSec` | top 20 each, as on the Top Gainers/Losers page |
| 1-minute prices per stock | `/api/chart-databyindex-dynamic?index=<SYMBOL>EQN&type=symbol` | one price per minute for the whole session; also works after the close |

`NseClient` visits a normal NSE page first to obtain cookies, refreshes the session every 4 minutes or when NSE answers
403, serialises all calls and spaces them by 400 ms. The base URL is configurable (`nse.base-url`, default `https://www.nseindia.in`).

## 3. Daily timetable (IST, Mon–Fri, `CaptureJobs`)

| Time | Action | Stored as |
|---|---|---|
| on application start | pre-open + shortlist data + gainers/losers (slot depends on time) + full 1-minute data when the day is over | – |
| 09:05:30, 09:12:30 | pre-open F&O table + CSV | `preopen.json`, `preopen-fo.csv` |
| 09:16–09:59 every minute | 1-minute data of the shortlist (top 15 gainers + 15 losers by IEP change) | `intraday/<SYMBOL>.json` |
| 09:30:10 / 09:45:10 | F&O gainers & losers after 15 / 30 minutes | `movers-T15.json`, `movers-T30.json` |
| 15:45 | 1-minute data for every F&O stock | `intraday/*.json` |
| 16:05 | end-of-day gainers & losers | `movers-EOD.json` |

Files live in `data/<yyyy-MM-dd>/`. The day folder is taken from the date inside NSE's payload, and a past day is never
overwritten, so a holiday cannot corrupt history. Because the 1-minute series stays available after the close, every
day can be analysed later even if the application was not running during the session.

## 4. Strategy engine (`StrategyEngine`)

1. **Bias** – IEP vs previous close: ≥ +0.30 % → LONG, ≤ –0.30 % → SHORT, otherwise no trade.
2. **09:16 entry** – the first 1-minute candle (09:15) closes in the bias direction → enter at its close.
   Stop = candle low (LONG) / high (SHORT), never tighter than 0.25 %.
3. **09:20 entry** (only when the first candle opposed the bias) – the 09:15–09:19 block must be in the bias direction,
   close on the right side of the IEP, close in the top (LONG) / bottom (SHORT) 35 % of the block range, and the
   last candle must move with the trade. Entry at the 09:19 candle close, stop = block extreme.
4. **Exit** – first candle that closes against the position (`nse.reversal-candles`, default 1), the stop, or 15:15.

Every parameter is in `application.yml`. Candles are built from NSE's per-minute prints (open = previous close, high/low from
the prints inside the minute), and prices are those of the cash stock used as a proxy for its future.

## 5. "Stayed high / stayed low" analysis (`AnalysisService`)

For each stock with a pre-open gap ≥ 0.30 % the 1-minute closes of the day are compared with yesterday's close:

* **Gainer** – `STAYED_HIGH` if ≥ 80 % of closes were above the previous close and the day closed above it; `REVERSED_DOWN`
  if it closed below; otherwise `CHOPPY`.
* **Loser** – mirror image (`STAYED_LOW`, `REVERSED_UP`).
* The History tab accumulates these days per stock into a *sustain score* (share of gainer/loser days that were sustained).

## 6. REST API (`/api`)

`GET status, preopen, preopen/shortlist, preopen/csv, movers, setups, analysis, leaderboard, stock/{symbol}` (all accept `?date=yyyy-MM-dd`);
`POST capture/preopen, capture/movers/{T15|T30|EOD|LIVE}, capture/intraday/{shortlist|all}`.

## 7. UI

Dashboard (status, capture buttons, strategy summary, log) · Pre-Open (sortable/filterable table incl. buy/sell imbalance, shortlist
rank, result of the day, CSV download) · Gainers/Losers (+15 min, +30 min, EOD, consistency across snapshots) · Trade Setups (09:16 / 09:20
entries, exits, P&L) · Stayed High/Low · History · stock pop-up with full-day line chart and first-30-minute candlestick chart.

## 8. Today's Picks (`PicksService`)

Three ready-made lists, each with the top 5 LONG (buy CALL) and top 5 SHORT (buy PUT), refreshed every 15 s in market hours:

1. **Pre-open** - watch list from gap size, buy/sell order imbalance, liquidity and the stock's history.
2. **After the 09:15 candle (enter 09:16)** - only stocks whose first candle confirms the gap; entry, stop and target (1.5R).
3. **After the 09:19 candle (enter 09:20)** - re-runs the strategy on the first five candles: stocks still valid, either running since 09:16 or newly confirmed.

Score (0-100) = gap size (25) + imbalance (15) + liquidity (10) + historical probability (+-20) + candle/5-minute-block confirmation (up to 30).
Every row lists its reasons in plain words.

## 9. History database (H2, `data/db/fno`)

| Table | Content | Filled by |
|---|---|---|
| `daily_bar` | daily O/H/L/C/volume/delivery % of every F&O stock (about 18 months) | NSE daily bhavcopy download, automatic at start and 19:00 |
| `preopen`, `mover`, `minute_bar`, `day_stock` | captured pre-open table, gainers/losers, first 60 one-minute candles, daily verdicts | synced from the day files at start and 16:15 |
| `lot_size` | F&O lot sizes | NSE `fo_mktlots.csv` |
| `paper_trade` | paper trades (replay and live) | Paper Trading tab |

Prediction (`PredictionService`) answers: *after a gap in this direction, how often did the stock close beyond its open?*
The stock's own record is blended with all F&O stocks that had a similar gap (weight 15 days), so thin histories do not mislead.
Gap = open vs previous close in the daily history (the opening price is what the pre-open session produces).
Gaps larger than 20 % (splits/bonus) are ignored. The Study tab shows the ranking for the day and a per-stock drill-down.

## 10. Paper trading (`PaperService`)

* **Replay**: pick a stored day, stock, CALL/PUT, BUY/SELL, entry minute, exit rule (first reversal candle / fixed time / square-off), optional
  stop-loss and target on the premium. Premiums come from Black-Scholes (volatility = 30-day realised volatility, nearest monthly expiry = last
  Tuesday, ATM strike by a price-based step). P&L is in rupees using the real lot size.
* **Strategy test**: runs every 09:16 / 09:20 trade of a day as one bought ATM option and totals the rupee P&L, win rate and best/worst trade.
* **Live paper positions**: while the market is open the entry and the mark use the real NSE option-chain bid/ask/last; closing records P&L.
* All trades can be journaled in the database.

## 11. Auto paper-trader (`AutoPaperService`)

Forward test of the strategy with real NSE option prices (no real orders):

* 09:16 - for the top picks of the "after 09:15 candle" list, buy an ATM CALL (LONG) or PUT (SHORT) at the option's ask, 1 lot each
  (`nse.auto-paper-lots`). 09:20 - the same for new picks of the "after 09:19 candle" list that were not bought at 09:16.
* Every minute the stored 1-minute data of open positions is refreshed and the strategy exit rules run (first reversal candle,
  stock stop, 15:15 square-off); the position is closed at the option's bid and the result stored in `paper_trade` (mode AUTO).
* Positions left from an earlier day (application was not running) are closed flat as NOT_MANAGED and excluded from statistics.
* The Auto Paper-Trader tab shows open positions, win rate, total/average P&L, day-by-day P&L, an equity curve and every trade.
* Switch off with `nse.auto-paper-enabled: false`.

## 12. Exit rules (reversal or EMA)

Every place that closes a trade can use one of five rules: the first reversal candle (default for Trade Setups and analysis),
or a candle closing beyond an EMA - period 9 or 20 on 1-minute or 5-minute candles (`Ema`, `StrategyEngine.ExitSpec`).
The stock stop and the 15:15 square-off always stay active. Choose the rule on the Trade Setups tab, the replay simulator, the options
strategy test and the stock chart (EMA 9/20 lines, 1 or 5-minute). The auto paper-trader uses `nse.auto-paper-exit` (default `EMA`, period 9,
1-minute); the picks always use the reversal rule to decide whether an entry is still valid.
The EMA is seeded from the first candle (first 5-minute candle on the 5-minute setting), so the first 10-20 minutes are rough.
`/api/paper/compare` and the "Compare exit rules" panel run one day through all five rules, for all trades and for the 09:16 top picks.
Predictions used in a replay only see history from days before that day.

## 13. Known limits

* Option premiums in replays are model estimates (NSE has no historical option prices): they ignore bid-ask spread, skew and intraday IV change.
* Live option prices were verified only on the last session's closing quotes; they are read from the same endpoint used during market hours.

* NSE offers no historical pre-open/gainer data, so history starts the day the application is first run.
* 1-minute data is one print per minute, so candle high/low are approximations; real fills will differ.
* Lot sizes, option strikes and brokerage are not modelled; P&L is percent on price.
* NSE may change or rate-limit its web endpoints; the client retries, but endpoints are outside this project's control.
