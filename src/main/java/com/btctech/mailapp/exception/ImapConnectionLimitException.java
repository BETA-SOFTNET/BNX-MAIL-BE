package com.btctech.mailapp.exception;

/**
 * Thrown when Dovecot IMAP rejects a connection due to per-user/IP connection limits
 * (e.g. mail_max_userip_connections) or local per-account IMAP concurrency capacity is saturated.
 */
public class ImapConnectionLimitException extends MailException {
    public ImapConnectionLimitException(String message) {
        super(message);
    }

    public ImapConnectionLimitException(String message, Throwable cause) {
        super(message, cause);
    }
}
