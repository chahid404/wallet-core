package com.walletcore.api.statement;

public class InvalidCursorException extends RuntimeException {

    public InvalidCursorException(Throwable cause) {
        super("Statement cursor is not valid", cause);
    }

    public InvalidCursorException() {
        super("Statement cursor is not valid");
    }
}
