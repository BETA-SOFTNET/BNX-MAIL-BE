package com.btctech.mailapp.controller;

import com.btctech.mailapp.dto.ApiResponse;
import com.btctech.mailapp.entity.MailLabel;
import com.btctech.mailapp.service.MailLabelService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@Slf4j
@RestController
@RequestMapping("/api/mail/labels")
@RequiredArgsConstructor
public class MailLabelController {

    private final MailLabelService labelService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.btctech.mailapp.service.MailboxService mailboxService;

    private String resolveEmail(Authentication authentication) {
        if (authentication == null) return null;
        String name = authentication.getName();
        return mailboxService != null ? mailboxService.resolveMailboxEmail(name) : name;
    }

    @GetMapping
    public ResponseEntity<ApiResponse<List<MailLabel>>> getLabels(Authentication authentication) {
        String email = resolveEmail(authentication);
        return ResponseEntity.ok(ApiResponse.success(labelService.getLabels(email), "Labels retrieved"));
    }

    @PostMapping
    public ResponseEntity<ApiResponse<MailLabel>> createLabel(
            @RequestBody MailLabel request,
            Authentication authentication) {
        String email = resolveEmail(authentication);
        MailLabel label = labelService.createLabel(email, request.getName(), request.getColorHex(), request.getParentId());
        return ResponseEntity.ok(ApiResponse.success(label, "Label created successfully"));
    }

    @PutMapping("/{id}")
    public ResponseEntity<ApiResponse<MailLabel>> updateLabel(
            @PathVariable Long id,
            @RequestBody MailLabel request,
            Authentication authentication) {
        String email = resolveEmail(authentication);
        MailLabel label = labelService.updateLabel(email, id, request.getName(), request.getColorHex(), request.getParentId());
        return ResponseEntity.ok(ApiResponse.success(label, "Label updated successfully"));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<ApiResponse<Void>> deleteLabel(
            @PathVariable Long id,
            Authentication authentication) {
        String email = resolveEmail(authentication);
        labelService.deleteLabel(email, id);
        return ResponseEntity.ok(ApiResponse.success(null, "Label deleted successfully"));
    }

    @PostMapping("/apply/{uid}")
    public ResponseEntity<ApiResponse<Void>> applyLabel(
            @PathVariable String uid,
            @RequestParam String folder,
            @RequestParam Long labelId,
            Authentication authentication) {
        String email = resolveEmail(authentication);
        labelService.applyLabelToEmail(email, uid, folder, labelId);
        return ResponseEntity.ok(ApiResponse.success(null, "Label applied successfully"));
    }

    @DeleteMapping("/remove/{uid}")
    public ResponseEntity<ApiResponse<Void>> removeLabel(
            @PathVariable String uid,
            @RequestParam String folder,
            @RequestParam Long labelId,
            Authentication authentication) {
        String email = resolveEmail(authentication);
        labelService.removeLabelFromEmail(email, uid, folder, labelId);
        return ResponseEntity.ok(ApiResponse.success(null, "Label removed successfully"));
    }
}
