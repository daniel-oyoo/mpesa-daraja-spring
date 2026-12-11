package com.daniel.service;

import com.daniel.config.MpesaConfig;
import com.daniel.dto.request.MpesaStkPushRequest;
import com.daniel.dto.request.StkPushRequest;
import com.daniel.dto.response.StkPushResponse;
import com.daniel.exception.DuplicateRequestException;
import com.daniel.exception.MpesaUnavailableException;
import com.daniel.model.Transaction;
import com.daniel.repository.TransactionRepository;
import com.daniel.util.MpesaPasswordGenerator;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.UnknownHostException;

/**
 * Push service responsible for building and sending the STK Push payload to Safaricom,
 * obtaining a valid token via AuthService.refreshToken(), creating the transaction record,
 * and marking it as PENDING.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StkPushService {

    private final MpesaConfig config;
    private final AuthService authService;
    private final TransactionRepository transactionRepository;
    private final OkHttpClient httpClient;
    private final ObjectMapper objectMapper;

    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    /**
     * Core push logic: checks for duplicate pending transactions, sends the payload
     * to Safaricom using a token from AuthService.refreshToken(), persists the
     * transaction, and marks its status as PENDING.
     */
    @Transactional
    public StkPushResponse stkPush(StkPushRequest request) {
        // Prevent duplicate in-flight STK pushes for the same account reference
        if (transactionRepository.existsByAccountReferenceAndStatus(
                request.getAccountReference(), Transaction.TransactionStatus.PENDING)) {
            throw new DuplicateRequestException(
                    "A pending transaction already exists for reference: "
                            + request.getAccountReference());
        }

        String timestamp = MpesaPasswordGenerator.generateTimestamp();
        String password = MpesaPasswordGenerator.generatePassword(
                config.getShortcode(), config.getPasskey(), timestamp);

        MpesaStkPushRequest mpesaRequest = MpesaStkPushRequest.builder()
                .businessShortCode(config.getShortcode())
                .password(password)
                .timestamp(timestamp)
                .transactionType(config.getTransactionType())
                .amount(request.getAmount())
                .partyA(request.getPhoneNumber())
                .partyB(config.getShortcode())
                .phoneNumber(request.getPhoneNumber())
                .callBackUrl(config.getCallbackUrl())
                .accountReference(request.getAccountReference())
                .transactionDesc(request.getDescription())
                .build();

        log.info("Sending STK Push payload to Safaricom for ref={}", request.getAccountReference());

        // Requires a valid token from AuthService before calling Safaricom
        StkPushResponse response = callMpesa(mpesaRequest);

        // Create transaction record and mark it PENDING awaiting callback confirmation
        Transaction tx = new Transaction();
        tx.setCheckoutRequestId(response.getCheckoutRequestId());
        tx.setMerchantRequestId(response.getMerchantRequestId());
        tx.setAccountReference(request.getAccountReference());
        tx.setPhoneNumber(request.getPhoneNumber());
        tx.setAmount(new BigDecimal(request.getAmount()));
        tx.setDescription(request.getDescription());
        tx.setStatus(Transaction.TransactionStatus.PENDING);
        transactionRepository.save(tx);

        log.info("STK Push transaction created as PENDING: checkoutId={}, ref={}",
                response.getCheckoutRequestId(), request.getAccountReference());

        return response;
    }

    private StkPushResponse callMpesa(MpesaStkPushRequest mpesaRequest) {
        try {
            // Retrieve/refresh token through AuthService before attaching Bearer header
            String token = authService.refreshToken();
            String json = objectMapper.writeValueAsString(mpesaRequest);

            Request request = new Request.Builder()
                    .url(config.getBaseUrl() + "/mpesa/stkpush/v1/processrequest")
                    .post(RequestBody.create(json, JSON))
                    .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
                    .addHeader("Content-Type", "application/json")
                    .addHeader("Authorization", "Bearer " + token)
                    .build();

            try (Response response = httpClient.newCall(request).execute()) {
                if (response.body() == null) {
                    throw new RuntimeException("Empty response from M-Pesa");
                }
                String body = response.body().string();
                if (!response.isSuccessful()) {
                    log.error("M-Pesa STK Push failed: {} - {}", response.code(), body);
                    throw new RuntimeException("M-Pesa error: " + body);
                }
                return objectMapper.readValue(body, StkPushResponse.class);
            }
        } catch (UnknownHostException e) {
            log.warn("M-Pesa endpoint unreachable; check network or DNS");
            throw new MpesaUnavailableException("M-Pesa is unreachable", e);
        } catch (IOException e) {
            log.error("M-Pesa STK Push request or JSON serialization/parsing failed", e);
            throw new RuntimeException("Failed to process STK Push request", e);
        }
    }
}