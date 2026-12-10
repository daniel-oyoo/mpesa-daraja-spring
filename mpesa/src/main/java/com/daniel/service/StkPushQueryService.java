package com.daniel.service;

import com.daniel.config.MpesaConfig;
import com.daniel.exception.TransactionNotFoundException;
import com.daniel.model.Transaction;
import com.daniel.repository.TransactionRepository;
import com.daniel.util.MpesaPasswordGenerator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@Service
@RequiredArgsConstructor
public class StkPushQueryService{

    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private static final long QUERY_INTERVAL_SECONDS = 10;//changed from 5 

    private final MpesaConfig config;
    private final MpesaAuthService authService;
    private final OkHttpClient httpClient;
    private final TransactionRepository transactionRepository;
    private final TransactionServiceManual transactionService;
    private final ConcurrentHashMap<String, Instant> lastQueryAt = new ConcurrentHashMap<>();


    //shedule this to resolve request all pending every fifteen minutes 
    //potential race with ongoing
    public void requestReconciliation(String checkoutRequestId) {
        Instant now = Instant.now();
        AtomicBoolean shouldQuery = new AtomicBoolean();
        lastQueryAt.compute(checkoutRequestId, (key, lastQuery) -> {
            if (lastQuery == null || !lastQuery.plusSeconds(QUERY_INTERVAL_SECONDS).isAfter(now)) {
                shouldQuery.set(true);
                return now;
            }
            return lastQuery;
        });
        lastQueryAt.entrySet().removeIf(entry ->
                entry.getValue().plusSeconds(QUERY_INTERVAL_SECONDS * 2).isBefore(now));
        if (shouldQuery.get()) {
            queryPendingTransaction(checkoutRequestId);
        }
    }

    private void queryPendingTransaction(String checkoutRequestId) {
        Transaction transaction = transactionRepository.findByCheckoutRequestId(checkoutRequestId)
                .orElseThrow(() -> new TransactionNotFoundException(
                        "Transaction not found: " + checkoutRequestId));
        if (transaction.getStatus() != Transaction.TransactionStatus.PENDING) {
            return;
        }

        try {
            String responseBody = queryMPesa(checkoutRequestId);
            String responseCode = extractJsonValue(responseBody, "ResponseCode");
            if (responseCode != null && !"0".equals(responseCode)) {
                log.warn("M-Pesa STK query rejected: checkoutId={}, responseCode={}, description={}",
                        checkoutRequestId, responseCode, extractJsonValue(responseBody, "ResponseDescription"));
                return;
            }

            String resultCodeValue = extractJsonValue(responseBody, "ResultCode");
            if (resultCodeValue == null || resultCodeValue.isBlank()
                    || "null".equalsIgnoreCase(resultCodeValue)) {
                log.debug("M-Pesa STK query has no transaction result yet: checkoutId={}", checkoutRequestId);
                return;
            }

            int resultCode = Integer.parseInt(resultCodeValue);
            String resultDescription = extractJsonValue(responseBody, "ResultDesc");
            transactionService.processQueryResult(checkoutRequestId, resultCode, resultDescription);
        } catch (IOException e) {
            log.warn("M-Pesa STK query failed for checkoutId={}", checkoutRequestId, e);
        } catch (IllegalArgumentException e) {
            log.error("M-Pesa STK query returned an invalid result for checkoutId={}: {}",
                    checkoutRequestId, e.getMessage(), e);
        }
    }

    private String queryMPesa(String checkoutRequestId) throws IOException {
        String timestamp = MpesaPasswordGenerator.generateTimestamp();
        String password = MpesaPasswordGenerator.generatePassword(
                config.getShortcode(), config.getPasskey(), timestamp);
        String requestJson = "{"
                + "\"BusinessShortCode\":\"" + escapeJson(config.getShortcode()) + "\","
                + "\"Password\":\"" + password + "\","
                + "\"Timestamp\":\"" + timestamp + "\","
                + "\"CheckoutRequestID\":\"" + escapeJson(checkoutRequestId) + "\""
                + "}";

        Request request = new Request.Builder()
                .url(config.getBaseUrl() + "/mpesa/stkpushquery/v1/query")
                .post(RequestBody.create(requestJson, JSON))
                .addHeader("Authorization", "Bearer " + authService.getAccessToken())
                .addHeader("Content-Type", "application/json")
                .build();

        try (Response response = httpClient.newCall(request).execute()) {
            if (response.body() == null) {
                throw new IOException("Empty response from M-Pesa STK query (HTTP " + response.code() + ")");
            }
            String body = response.body().string();
            if (!response.isSuccessful()) {
                throw new IOException("M-Pesa STK query failed with HTTP " + response.code() + ": " + body);
            }
            return body;
        }
    }

    private String extractJsonValue(String json, String key) {
        String searchKey = "\"" + key + "\"";
        int keyIndex = json.indexOf(searchKey);
        if (keyIndex < 0) {
            return null;
        }
        int colonIndex = json.indexOf(':', keyIndex + searchKey.length());
        if (colonIndex < 0) {
            return null;
        }
        int valueStart = colonIndex + 1;
        while (valueStart < json.length() && Character.isWhitespace(json.charAt(valueStart))) {
            valueStart++;
        }
        if (valueStart >= json.length()) {
            return null;
        }
        if (json.charAt(valueStart) == '"') {
            StringBuilder value = new StringBuilder();
            boolean escaped = false;
            for (int i = valueStart + 1; i < json.length(); i++) {
                char character = json.charAt(i);
                if (escaped) {
                    value.append(character);
                    escaped = false;
                } else if (character == '\\') {
                    escaped = true;
                } else if (character == '"') {
                    return value.toString();
                } else {
                    value.append(character);
                }
            }
            return null;
        }

        int valueEnd = valueStart;
        while (valueEnd < json.length()) {
            char character = json.charAt(valueEnd);
            if (character == ',' || character == '}' || character == ']' || Character.isWhitespace(character)) {
                break;
            }
            valueEnd++;
        }
        return json.substring(valueStart, valueEnd);
    }

    private String escapeJson(String value) {
        StringBuilder escaped = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char character = value.charAt(i);
            if (character == '"' || character == '\\') {
                escaped.append('\\');
            }
            if (character < 0x20) {
                escaped.append(String.format("\\u%04x", (int) character));
            } else {
                escaped.append(character);
            }
        }
        return escaped.toString();
    }
}
