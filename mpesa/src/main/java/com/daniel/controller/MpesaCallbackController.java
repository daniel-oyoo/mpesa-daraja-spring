package com.daniel.controller;

import com.daniel.dto.response.CallbackResponse;
import com.daniel.service.CallbackService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

@Slf4j
@RestController
@RequestMapping("/api/v1/mpesa")
@RequiredArgsConstructor
public class MpesaCallbackController {

    private final CallbackService callbackService;

    @PostMapping("/callback")
    public ResponseEntity<Map<String,String>> callback(@RequestBody CallbackResponse callback) {
        log.info("Received M-Pesa callback");

        CompletableFuture.runAsync(() -> {
            try {
                if (callback == null) {
                    log.warn("Received null M-Pesa callback payload");
                    return;
                }
                callbackService.processCallback(callback);
            } catch (Exception e) {
                log.error("Failed to process M-Pesa callback", e);
                // Always acknowledge 200 OK to Safaricom so it does not repeatedly retry
            }
        });

        return ResponseEntity.ok(Map.of(
                "ResultCode", "0",
                "ResultDesc", "Callback processed successfully"
        ));
    }
}