package com.btctech.mailapp.exception;

import com.btctech.mailapp.dto.ApiResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

import java.util.HashMap;
import java.util.Map;

@Slf4j
@ControllerAdvice
public class GlobalExceptionHandler {

    /**
     * Handle IMAP connection-limit exhaustion -> 503 Service Unavailable
     */
    @ExceptionHandler(ImapConnectionLimitException.class)
    public ResponseEntity<ApiResponse<Object>> handleImapConnectionLimitException(ImapConnectionLimitException ex) {
        log.warn("ImapConnectionLimitException: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(ApiResponse.error(
                        "Mailbox server is temporarily busy (connection limit reached). Please wait a moment and try again.",
                        "IMAP_CONNECTION_LIMIT"));
    }

    /**
     * Handle MailException -> mapped HttpStatus (default 400 Bad Request, or 503 for mail delivery unavailability)
     */
    @ExceptionHandler(MailException.class)
    public ResponseEntity<ApiResponse<Object>> handleMailException(MailException ex) {
        log.warn("MailException ({}): {}", ex.getHttpStatus(), ex.getMessage());
        ApiResponse<Object> body = ex.getErrorCode() != null
                ? ApiResponse.error(ex.getMessage(), ex.getErrorCode())
                : ApiResponse.error(ex.getMessage());
        HttpStatus status = ex.getHttpStatus() != null ? ex.getHttpStatus() : HttpStatus.BAD_REQUEST;
        return ResponseEntity.status(status).body(body);
    }

    /**
     * Handle MailSecurityException → 403 Forbidden
     */
    @ExceptionHandler(MailSecurityException.class)
    public ResponseEntity<ApiResponse<Object>> handleMailSecurityException(MailSecurityException ex) {
        log.warn("MailSecurityException: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(ApiResponse.error(ex.getMessage()));
    }

    /**
     * Handle AccessDeniedException → 403 Forbidden
     */
    @ExceptionHandler(org.springframework.security.access.AccessDeniedException.class)
    public ResponseEntity<ApiResponse<Object>> handleAccessDeniedException(org.springframework.security.access.AccessDeniedException ex) {
        log.warn("AccessDeniedException: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(ApiResponse.error(ex.getMessage()));
    }

    /**
     * Handle file size limit exceeded -> 413 Payload Too Large
     */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiResponse<Object>> handleMaxUploadSizeExceeded(MaxUploadSizeExceededException ex) {
        log.warn("Attachment upload exceeds configured size limit: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                .body(ApiResponse.error(
                        "Uploaded file exceeds the maximum allowed attachment size limit.",
                        "FILE_TOO_LARGE"));
    }

    /**
     * Handle malformed or missing multipart requests -> 400 Bad Request
     */
    @ExceptionHandler({MultipartException.class, MissingServletRequestPartException.class})
    public ResponseEntity<ApiResponse<Object>> handleMultipartException(Exception ex) {
        log.warn("Invalid multipart upload request: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error(
                        "Invalid attachment upload request. Please ensure a valid file is selected.",
                        "INVALID_MULTIPART_REQUEST"));
    }

    /**
     * Handle validation errors → 400 Bad Request with field details
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Object>> handleValidationErrors(MethodArgumentNotValidException ex) {
        Map<String, String> errors = new HashMap<>();
        ex.getBindingResult().getFieldErrors().forEach(error ->
                errors.put(error.getField(), error.getDefaultMessage()));
        log.warn("Validation failed: {}", errors);
        String message = "Validation failed: " + errors.toString();
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error(message));
    }

    /**
     * Handle malformed or unreadable JSON request bodies → 400 Bad Request
     */
    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    public ResponseEntity<ApiResponse<Object>> handleUnreadableMessage(
            org.springframework.http.converter.HttpMessageNotReadableException ex) {
        log.warn("Malformed request payload: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error("Invalid request body format"));
    }

    /**
     * Handle transaction commit and JPA rollback errors → 500 without exposing internal DB details
     */
    @ExceptionHandler(org.springframework.transaction.TransactionSystemException.class)
    public ResponseEntity<ApiResponse<Object>> handleTransactionException(org.springframework.transaction.TransactionSystemException ex) {
        Throwable root = ex.getRootCause() != null ? ex.getRootCause() : ex;
        log.error("Transaction failed: {}", root.getMessage(), root);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ApiResponse.error("A server transaction error occurred while processing your request. Please try again."));
    }

    /**
     * Handle database data access errors without exposing internal SQL/column details
     */
    @ExceptionHandler(org.springframework.dao.DataAccessException.class)
    public ResponseEntity<ApiResponse<Object>> handleDataAccessException(org.springframework.dao.DataAccessException ex) {
        Throwable root = ex.getRootCause() != null ? ex.getRootCause() : ex;
        log.error("Database access error: {}", root.getMessage(), root);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ApiResponse.error("A server data error occurred while processing your request. Please try again."));
    }

    /**
     * Handle all other uncaught exceptions → 500 Internal Server Error without leaking internals
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Object>> handleGenericException(Exception ex) {
        log.error("Unhandled exception: ", ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ApiResponse.error("An unexpected server error occurred. Please try again later."));
    }
}
