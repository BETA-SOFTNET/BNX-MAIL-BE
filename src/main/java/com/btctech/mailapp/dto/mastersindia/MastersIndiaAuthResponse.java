package com.btctech.mailapp.dto.mastersindia;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class MastersIndiaAuthResponse {
    @JsonProperty("access_token")
    private String accessToken;

    @JsonProperty("expires_in")
    private Long expiresIn;

    @JsonProperty("token_type")
    private String tokenType;

    private Object error;

    @JsonProperty("error_description")
    private String errorDescription;

    private String message;

    private Object status;

    private AuthData data;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class AuthData {
        @JsonProperty("access_token")
        private String accessToken;

        @JsonProperty("expires_in")
        private Long expiresIn;

        @JsonProperty("token_type")
        private String tokenType;
    }

    public String resolveAccessToken() {
        if (accessToken != null && !accessToken.isBlank()) {
            return accessToken.trim();
        }
        if (data != null && data.getAccessToken() != null && !data.getAccessToken().isBlank()) {
            return data.getAccessToken().trim();
        }
        return null;
    }

    public Long resolveExpiresIn() {
        if (expiresIn != null) {
            return expiresIn;
        }
        return data != null ? data.getExpiresIn() : null;
    }

    public boolean hasError() {
        if (error instanceof Boolean b) {
            return Boolean.TRUE.equals(b);
        }
        if (error instanceof String s && !s.isBlank() && !"false".equalsIgnoreCase(s.trim())) {
            return true;
        }
        if (status instanceof Boolean b && Boolean.FALSE.equals(b)) {
            return true;
        }
        if (status instanceof String s) {
            String clean = s.trim();
            if ("false".equalsIgnoreCase(clean) || "error".equalsIgnoreCase(clean) || "failed".equalsIgnoreCase(clean)
                    || "failure".equalsIgnoreCase(clean)) {
                return true;
            }
        }
        return errorDescription != null && !errorDescription.isBlank();
    }

    public String resolveErrorSummary() {
        if (errorDescription != null && !errorDescription.isBlank()) {
            return errorDescription.trim();
        }
        if (message != null && !message.isBlank()) {
            return message.trim();
        }
        if (error instanceof String s && !s.isBlank()) {
            return s.trim();
        }
        return null;
    }
}
