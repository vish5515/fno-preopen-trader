# F&O Pre-Open Trader

Reads the NSE F&O pre-open table every morning, the F&O top gainers/losers after 15 min, 30 min and at the end of the day,
builds 1-minute candles and shows everything in a dashboard with the 09:16 / 09:20 opening-candle strategy results.
See [docs/DESIGN.md](docs/DESIGN.md).

## Run

```
mvn package
java -jar target/fno-preopen-trader-0.0.1-SNAPSHOT.jar
```

Open http://localhost:8085. Leave the application running on trading days from before 09:05 IST; it captures data by itself.
Starting it at any other time loads the latest available session. Captured data is stored in `./data/<date>/`.

If your Maven settings point to an unreachable mirror, run `mvn -s <settings-without-mirror.xml> package`.

Settings: [application.yml](src/main/resources/application.yml) (`nse.*`).

Data: day files in `./data/<date>/` and the H2 history database in `./data/db/`. On the first start the app downloads about
18 months of daily F&O history (a few minutes, paused 09:00-10:00 IST) to power the predictions.
