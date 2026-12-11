package com.daniel.controller;

import com.daniel.dto.request.StkPushRequest;
import com.daniel.dto.response.StkPushResponse;
import com.daniel.exception.TransactionNotFoundException;
import com.daniel.model.Transaction;
import com.daniel.repository.TransactionRepository;
import com.daniel.service.QueryService;
import com.daniel.service.StkPushService;
import com.daniel.util.InputSanitizer;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/mpesa")
@RequiredArgsConstructor
@Slf4j
public class StkPushController {

    // Third-last poll when remaining attempts counts down (e.g. 2 -> 1 -> 0)
    private static final int THIRD_LAST_REMAINING_ATTEMPTS = 2;

    private final StkPushService stkPushService;
    private final QueryService queryService;
    private final TransactionRepository transactionRepository;

    @PostMapping("/stk-push")
    public ResponseEntity<StkPushResponse> initiate(@Valid @RequestBody StkPushRequest request) {
        log.info("Step 1. Received stk push request with payload {}", request);
        InputSanitizer.sanitizeObject(request);
        InputSanitizer.sanitizeString(
                request.getPhoneNumber(),
                request.getAmount(),
                request.getAccountReference(),
                request.getDescription()
        );
        return ResponseEntity.ok(stkPushService.stkPush(request));
    }

    @GetMapping("/stk-push/status/{checkoutId}")
    public ResponseEntity<Map<String,Object>> status(
            @PathVariable String checkoutId,
            @RequestParam(name = "remainingAttempts", required = false) Integer remainingAttempts
    ) {
        InputSanitizer.sanitizeString(checkoutId);

        Transaction tx = findTransaction(checkoutId);

        // Only query Safaricom directly if still PENDING on the third-last poll attempt
        if (tx.getStatus() == Transaction.TransactionStatus.PENDING
                && remainingAttempts != null
                && remainingAttempts == THIRD_LAST_REMAINING_ATTEMPTS) {
            queryService.queryForPollFallback(checkoutId);
            tx = findTransaction(checkoutId);
        }

        return ResponseEntity.ok(Map.of(
                "checkoutRequestId", tx.getCheckoutRequestId(),
                "status", tx.getStatus().name(),
                "resultCode", tx.getResultCode() == null ? -1 : tx.getResultCode(),
                "resultDesc", tx.getResultDesc() == null ? "" : tx.getResultDesc(),
                "receipt", tx.getMpesaReceiptNumber() == null ? "" : tx.getMpesaReceiptNumber()
        ));
    }

    private Transaction findTransaction(String checkoutId) {
        return transactionRepository.findByCheckoutRequestId(checkoutId)
                .orElseThrow(() -> new TransactionNotFoundException("Transaction not found: " + checkoutId));
    }
}