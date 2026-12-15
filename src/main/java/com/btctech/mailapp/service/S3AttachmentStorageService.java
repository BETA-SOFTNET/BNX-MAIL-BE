package com.btctech.mailapp.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;

/**
 * S3-compatible object storage service for BNX Mail attachments.
 * Supports AWS S3 and S3-compatible endpoints (e.g. E2E Networks, MinIO) via pre-signed or configured endpoint.
 */
@Slf4j
@Service
public class S3AttachmentStorageService {

    @Value("${s3.enabled:false}")
    private boolean enabled;

    @Value("${s3.endpoint:}")
    private String endpoint;

    @Value("${s3.region:ap-south-1}")
    private String region;

    @Value("${s3.bucket:}")
    private String bucket;

    @Value("${s3.access-key:}")
    private String accessKey;

    @Value("${s3.secret-key:}")
    private String secretKey;

    @Value("${s3.prefix:bnxmail-attachments/}")
    private String prefix;

    @Value("${s3.force-path-style:true}")
    private boolean forcePathStyle;

    public boolean isEnabled() {
        return enabled && bucket != null && !bucket.isBlank()
                && accessKey != null && !accessKey.isBlank()
                && secretKey != null && !secretKey.isBlank();
    }

    public String buildObjectKey(Long userId, String originalFilename) {
        String safeName = originalFilename == null ? "attachment"
                : originalFilename.replaceAll("[^a-zA-Z0-9._-]", "_");
        String cleanPrefix = (prefix != null && !prefix.isBlank())
                ? (prefix.endsWith("/") ? prefix : prefix + "/")
                : "bnxmail-attachments/";
        return cleanPrefix + (userId != null ? userId : "anon") + "/" + UUID.randomUUID() + "-" + safeName;
    }

    public String buildPublicUrl(String objectKey) {
        String base = (endpoint != null && !endpoint.isBlank())
                ? endpoint.replaceAll("/+$", "")
                : "https://" + bucket + ".s3." + region + ".amazonaws.com";
        if (endpoint != null && !endpoint.isBlank()) {
            return base + "/" + bucket + "/" + objectKey;
        }
        return base + "/" + objectKey;
    }
}
