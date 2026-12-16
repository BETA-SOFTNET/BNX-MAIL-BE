package com.btctech.mailapp.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.net.URI;
import java.util.UUID;

/**
 * S3-compatible object storage service for BNX Mail attachments.
 * Supports AWS S3 and S3-compatible endpoints (e.g. E2E Networks, MinIO).
 */
@Slf4j
@Service
public class S3AttachmentStorageService {

    @Value("${s3.enabled:false}")
    private boolean enabled;

    @Value("${s3.endpoint:https://in-south1-objectstore.e2enetworks.net}")
    private String endpoint;

    @Value("${s3.region:in-south1}")
    private String region;

    @Value("${s3.bucket:betastorage}")
    private String bucket;

    @Value("${s3.access-key:}")
    private String accessKey;

    @Value("${s3.secret-key:}")
    private String secretKey;

    @Value("${s3.prefix:bnxmail-attachments/}")
    private String prefix;

    @Value("${s3.force-path-style:true}")
    private boolean forcePathStyle;

    private volatile S3Client s3Client;

    public boolean isEnabled() {
        return enabled && bucket != null && !bucket.isBlank()
                && accessKey != null && !accessKey.isBlank()
                && secretKey != null && !secretKey.isBlank();
    }

    private S3Client getClient() {
        if (s3Client == null) {
            synchronized (this) {
                if (s3Client == null) {
                    var builder = S3Client.builder()
                            .region(Region.of(region))
                            .credentialsProvider(StaticCredentialsProvider.create(
                                    AwsBasicCredentials.create(accessKey, secretKey)))
                            .serviceConfiguration(S3Configuration.builder()
                                    .pathStyleAccessEnabled(forcePathStyle)
                                    .build());
                    if (endpoint != null && !endpoint.isBlank()) {
                        builder.endpointOverride(URI.create(endpoint));
                    }
                    s3Client = builder.build();
                }
            }
        }
        return s3Client;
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

    public String uploadBytes(String objectKey, byte[] data, String contentType) {
        if (!isEnabled()) {
            throw new IllegalStateException("S3 attachment storage is not enabled or missing credentials.");
        }
        PutObjectRequest req = PutObjectRequest.builder()
                .bucket(bucket)
                .key(objectKey)
                .contentType(contentType != null ? contentType : "application/octet-stream")
                .build();
        getClient().putObject(req, RequestBody.fromBytes(data));
        log.info("[S3] Uploaded attachment to {}/{}", bucket, objectKey);
        return buildPublicUrl(objectKey);
    }

    public byte[] downloadBytes(String objectKey) {
        if (!isEnabled()) {
            throw new IllegalStateException("S3 attachment storage is not enabled or missing credentials.");
        }
        GetObjectRequest req = GetObjectRequest.builder()
                .bucket(bucket)
                .key(objectKey)
                .build();
        return getClient().getObjectAsBytes(req).asByteArray();
    }
}
