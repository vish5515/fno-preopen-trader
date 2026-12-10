package com.vishwas.fnotrader.store;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/** Makes symbols such as "M&amp;M" or "BAJAJ-AUTO" safe to use as file names and back. */
public final class SymbolFiles {

    private SymbolFiles() {
    }

    public static String encode(String symbol) {
        return URLEncoder.encode(symbol, StandardCharsets.UTF_8).replace("*", "%2A");
    }

    public static String decode(String name) {
        return URLDecoder.decode(name, StandardCharsets.UTF_8);
    }
}
