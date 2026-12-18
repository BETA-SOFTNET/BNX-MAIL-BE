package com.btctech.mailapp.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import jakarta.validation.constraints.*;
import lombok.Data;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class SendMailRequest {

    @NotBlank(message = "Recipient email is required")
    @JsonDeserialize(using = FlexibleRecipientDeserializer.class)
    private String to;

    @JsonDeserialize(using = FlexibleRecipientDeserializer.class)
    private String cc;

    @JsonDeserialize(using = FlexibleRecipientDeserializer.class)
    private String bcc;

    @NotBlank(message = "Subject is required")
    @Size(max = 500, message = "Subject cannot exceed 500 characters")
    private String subject;

    @NotBlank(message = "Email body is required")
    private String body;

    private String fromName;

    @JsonProperty("isHtml")
    private Boolean isHtml = false;

    @JsonProperty("isHtml")
    public Boolean getIsHtml() {
        return isHtml;
    }

    @JsonProperty("isHtml")
    public void setIsHtml(Boolean isHtml) {
        this.isHtml = isHtml;
    }

    private java.util.List<AttachmentInfo> attachments;

    private String uid;

    private Long id;

    private String draftUid;

    private Long draftId;

    @JsonProperty("isStarred")
    private Boolean isStarred;

    @JsonProperty("isStarred")
    public Boolean getIsStarred() {
        return isStarred;
    }

    @JsonProperty("isStarred")
    public void setIsStarred(Boolean isStarred) {
        this.isStarred = isStarred;
    }

    @JsonProperty("starred")
    public Boolean getStarred() {
        return isStarred;
    }

    @JsonProperty("starred")
    public void setStarred(Boolean starred) {
        this.isStarred = starred;
    }

    private String sendId;

    private Integer undoDelay;

    @JsonProperty("requestReadReceipt")
    private Boolean requestReadReceipt = false;

    @JsonProperty("readReceiptId")
    private String readReceiptId;

    private String inReplyTo;

    private String references;

    private String replyMode;

    private String sourceEmailUid;

    private String sourceFolder;

    public static class FlexibleRecipientDeserializer extends JsonDeserializer<String> {
        @Override
        public String deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            JsonNode node = p.getCodec().readTree(p);
            return flattenRecipientNode(node);
        }

        private static String flattenRecipientNode(JsonNode node) {
            if (node == null || node.isNull()) {
                return null;
            }
            if (node.isTextual()) {
                return node.asText();
            }
            if (node.isArray()) {
                List<String> parts = new ArrayList<>();
                for (JsonNode item : node) {
                    String flattened = flattenRecipientNode(item);
                    if (flattened != null && !flattened.trim().isEmpty()) {
                        parts.add(flattened.trim());
                    }
                }
                return String.join(", ", parts);
            }
            if (node.isObject()) {
                String address = firstText(node, "email", "address", "value", "recipientEmail", "recipient");
                String name = firstText(node, "name", "displayName", "label");
                if (address == null || address.trim().isEmpty()) {
                    return null;
                }
                String cleanAddress = address.trim();
                if (name != null && !name.trim().isEmpty() && !name.trim().equalsIgnoreCase(cleanAddress) && !cleanAddress.contains("<")) {
                    String escapedName = name.trim().replace("\"", "");
                    return "\"" + escapedName + "\" <" + cleanAddress + ">";
                }
                return cleanAddress;
            }
            return node.asText();
        }

        private static String firstText(JsonNode node, String... fieldNames) {
            for (String field : fieldNames) {
                JsonNode val = node.get(field);
                if (val != null && val.isTextual() && !val.asText().trim().isEmpty()) {
                    return val.asText();
                }
            }
            return null;
        }
    }
}
