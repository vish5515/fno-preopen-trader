package com.vishwas.fnotrader.nse;

import java.io.IOException;
import java.io.InputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.zip.GZIPInputStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.vishwas.fnotrader.config.NseProperties;

/**
 * Thin HTTP client for the public NSE website JSON/CSV endpoints. NSE requires cookies issued by a normal
 * page visit before its /api endpoints answer, so the client "warms up" a session and refreshes it when
 * it expires or is rejected. Calls are serialised and spaced out to stay polite to the exchange.
 */
@Component
public class NseClient {

    private static final Logger log = LoggerFactory.getLogger(NseClient.class);
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36";
    private static final long SESSION_TTL_MS = 4 * 60 * 1000L;
    private static final int MAX_ATTEMPTS = 3;

    private final NseProperties props;
    private final HttpClient http;
    private long warmedAt;
    private long lastCallAt;

    public NseClient(NseProperties props) {
        this.props = props;
        this.http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(15))
                .build();
    }

    /** GET a path on the NSE site (path must start with '/'). Returns the response body as text. */
    public synchronized String get(String path, String refererPath) {
        Exception last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                ensureSession();
                throttle();
                Response r = send(path, refererPath);
                if (r.status == 200 && !r.html && !r.body.isBlank()) {
                    return r.body;
                }
                last = new NseException("HTTP " + r.status + " for " + path);
                log.warn("NSE call {} failed (attempt {}): HTTP {}", path, attempt, r.status);
            } catch (IOException e) {
                last = e;
                log.warn("NSE call {} failed (attempt {}): {}", path, attempt, e.toString());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new NseException("Interrupted while calling " + path, e);
            }
            warmedAt = 0;
            sleep(1500L * attempt);
        }
        throw new NseException("NSE request failed after " + MAX_ATTEMPTS + " attempts: " + path, last);
    }

    private void ensureSession() throws IOException, InterruptedException {
        if (System.currentTimeMillis() - warmedAt < SESSION_TTL_MS) {
            return;
        }
        Response r = send("/market-data/top-gainers-losers", null);
        if (r.status >= 400) {
            throw new IOException("NSE warm-up returned HTTP " + r.status);
        }
        warmedAt = System.currentTimeMillis();
    }

    private void throttle() {
        long wait = props.requestDelayMs() - (System.currentTimeMillis() - lastCallAt);
        if (wait > 0) {
            sleep(wait);
        }
        lastCallAt = System.currentTimeMillis();
    }

    private Response send(String path, String refererPath) throws IOException, InterruptedException {
        String base = props.baseUrl();
        return sendUrl(base + path, refererPath == null ? null : base + refererPath);
    }

    /** GET a full URL (e.g. the NSE archive host). 404 yields empty (file not published / holiday). */
    public synchronized java.util.Optional<String> getOptional(String absoluteUrl) {
        Exception last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                ensureSession();
                throttle();
                Response r = sendUrl(absoluteUrl, props.baseUrl() + "/");
                if (r.status == 404) {
                    return java.util.Optional.empty();
                }
                if (r.status == 200 && !r.html && !r.body.isBlank()) {
                    return java.util.Optional.of(r.body);
                }
                last = new NseException("HTTP " + r.status + " for " + absoluteUrl);
            } catch (IOException e) {
                last = e;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new NseException("Interrupted while calling " + absoluteUrl, e);
            }
            warmedAt = 0;
            sleep(1500L * attempt);
        }
        throw new NseException("NSE request failed after " + MAX_ATTEMPTS + " attempts: " + absoluteUrl, last);
    }

    private Response sendUrl(String url, String referer) throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(60))
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json, text/csv, text/plain, */*")
                .header("Accept-Language", "en-US,en;q=0.9");
        if (referer != null) {
            b.header("Referer", referer);
        }
        HttpResponse<InputStream> resp = http.send(b.GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = resp.body()) {
            boolean gzip = resp.headers().firstValue("Content-Encoding").orElse("").toLowerCase().contains("gzip");
            byte[] bytes = (gzip ? new GZIPInputStream(in) : in).readAllBytes();
            String type = resp.headers().firstValue("Content-Type").orElse("").toLowerCase();
            return new Response(resp.statusCode(), type.contains("text/html"), new String(bytes, StandardCharsets.UTF_8));
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private record Response(int status, boolean html, String body) {
    }
}
