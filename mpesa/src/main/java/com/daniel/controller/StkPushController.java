package com.daniel.controller;

import com.daniel.dto.request.StkPushRequest;
import com.daniel.dto.response.StkPushResponse;
import com.daniel.exception.TransactionNotFoundException;
import com.daniel.model.Transaction;
import com.daniel.repository.TransactionRepository;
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

    private final StkPushService stkPushService;
    private final TransactionRepository transactionRepository;

    @PostMapping("/stk-push")
    public ResponseEntity<StkPushResponse> initiate(@Valid @RequestBody StkPushRequest request) {
        log.info(
            "Step 1 . Received stk push request with payload {} \n"
             + request
        );
        InputSanitizer.sanitizeObject(request);
        InputSanitizer.sanitizeString(
            request.getPhoneNumber(),
            request.getAmount(),
            request.getAccountReference(),
            request.getDescription()
        );
        return ResponseEntity.ok(stkPushService.initiateStkPush(request));
    }

    @GetMapping("/stk-push/status/{checkoutId}")
    public ResponseEntity<Map<String, Object>> status(@PathVariable String checkoutId) {
        /**
         * from front end 
         * {
         * remaining attempt : number 
         * }
         * 
         * our back end does is remianing == 2 
         * good so is it resolved aka still pending 
         * 
         * if so query mpesa direct instead of queryting our db note 
         * mpesa results or callbacks if the final and sole source of truth when it comes to resolving 
         * pending or transaction issues
         * 
         */
        InputSanitizer.sanitizeString(checkoutId);
        Transaction tx = transactionRepository.findByCheckoutRequestId(checkoutId)
                .orElseThrow(() -> new TransactionNotFoundException("Transaction not found: " + checkoutId));

        return ResponseEntity.ok(Map.of(
                "checkoutRequestId", tx.getCheckoutRequestId(),
                "status", tx.getStatus().name(),
                "resultCode", tx.getResultCode() == null ? -1 : tx.getResultCode(),
                "resultDesc", tx.getResultDesc() == null ? "" : tx.getResultDesc(),
                "receipt", tx.getMpesaReceiptNumber() == null ? "" : tx.getMpesaReceiptNumber()
        ));
    }
}