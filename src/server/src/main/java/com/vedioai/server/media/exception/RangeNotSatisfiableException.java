package com.vedioai.server.media.exception;

public class RangeNotSatisfiableException extends RuntimeException {

    public RangeNotSatisfiableException() {
        super("range not satisfiable");
    }
}