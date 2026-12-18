package com.btctech.mailapp.exception;

import org.springframework.http.HttpStatus;

public class MailException extends RuntimeException {
    private final String errorCode;
    private final HttpStatus httpStatus;

    public MailException(String message) {
        super(message);
        this.errorCode = null;
        this.httpStatus = HttpStatus.BAD_REQUEST;
    }

    public MailException(String message, String errorCode) {
        super(message);
        this.errorCode = errorCode;
        this.httpStatus = HttpStatus.BAD_REQUEST;
    }

    public MailException(String message, String errorCode, HttpStatus httpStatus) {
        super(message);
        this.errorCode = errorCode;
        this.httpStatus = httpStatus != null ? httpStatus : HttpStatus.BAD_REQUEST;
    }

    public MailException(String message, Throwable cause) {
        super(message, cause);
        this.errorCode = null;
        this.httpStatus = HttpStatus.BAD_REQUEST;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public HttpStatus getHttpStatus() {
        return httpStatus;
    }
}
