package com.vishwas.fnotrader.nse;

public class NseException extends RuntimeException {

    public NseException(String message) {
        super(message);
    }

    public NseException(String message, Throwable cause) {
        super(message, cause);
    }
}
