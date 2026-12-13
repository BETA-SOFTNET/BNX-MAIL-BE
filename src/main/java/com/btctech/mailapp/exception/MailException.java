package com.btctech.mailapp.exception;

public class MailException extends RuntimeException {
    private final String errorCode;

    public MailException(String message) {
        super(message);
        this.errorCode = null;
    }

    public MailException(String message, String errorCode) {
        super(message);
        this.errorCode = errorCode;
    }

    public MailException(String message, Throwable cause) {
        super(message, cause);
        this.errorCode = null;
    }

    public String getErrorCode() {
        return errorCode;
    }
}
