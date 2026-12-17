package com.btctech.mailapp.exception;

import org.springframework.http.HttpStatus;

public class GstVerificationException extends RuntimeException {

    private final HttpStatus status;
    private final String errorCode;

    public GstVerificationException(HttpStatus status, String message) {
        this(status, null, message);
    }

    public GstVerificationException(HttpStatus status, String errorCode, String message) {
        super(message);
        this.status = status != null ? status : HttpStatus.BAD_REQUEST;
        this.errorCode = errorCode;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getErrorCode() {
        return errorCode;
    }
}
