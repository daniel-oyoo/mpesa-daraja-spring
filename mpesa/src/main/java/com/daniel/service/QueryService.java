package com.daniel.service;

import com.daniel.config.MpesaConfig;
import com.daniel.exception.TransactionNotFoundException;
import com.daniel.model.Transaction;
import com.daniel.repository.TransactionRepository;
import com.daniel.util.MpesaPasswordGenerator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
@RequiredArgsConstructor
public class QueryService {

    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private static final long RECONCILE_INTERVAL_MS = 15 * 60 * 1000L;
    private static final Duration RECONCILE_COOLDOWN = Duration.ofMinutes(14);
    private static final Duration POLL_QUERY_COOLDOWN = Duration.ofSeconds(8);
    private static final Duration MIN_AGE_BEFORE_QUERY = Duration.ofSeconds(15);
    private static final long INTER_CALL_DELAY_MS = 250L;

    private final MpesaConfig config;
    private final AuthService authService;
    private final OkHttpClient httpClient;
    private final TransactionRepository transactionRepository;
    private final CallbackService callbackService;
    private final ObjectMapper objectMapper;

    // Separate cooldown maps so on-demand poll checks do not interfere with 15-min reconcile()
    private final ConcurrentHashMap<String, Instant> lastReconciledAt = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Instant> lastPollQueriedAt = new ConcurrentHashMap<>();

    /**
     * Scheduled every 15 minutes to resolve PENDING transactions that have not been
     * finalized by callbacks.
     */
    @Scheduled(fixedRate = RECONCILE_INTERVAL_MS)
    public void reconcile() {
        Instant now = Instant.now();
        evictStaleEntries(lastReconciledAt, now, RECONCILE_COOLDOWN.multipliedBy(2));

        List<Transaction> pendingTransactions = transactionRepository
                .findByStatus(Transaction.TransactionStatus.PENDING);

        if (pendingTransactions.isEmpty()) {
            log.debug("Reconciliation complete: no PENDING transactions found");
            return;
        }

        log.info("Starting 15-minute reconciliation for {} PENDING transaction(s)",
                pendingTransactions.size());

        for (Transaction tx : pendingTransactions) {
            String checkoutId = tx.getCheckoutRequestId();
            if (checkoutId == null || checkoutId.isBlank()) {
                continue;
            }

            if (isTooYoung(tx)) {
                continue;
            }

            if (!tryAcquireSlot(lastReconciledAt, checkoutId, now, RECONCILE_COOLDOWN)) {
                continue;
            }

            try {
                queryTnxStatus(checkoutId);
                Thread.sleep(INTER_CALL_DELAY_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                log.warn("Reconciliation interrupted while processing checkoutId={}", checkoutId);
                break;
            } catch (Exception e) {
                log.warn("Reconciliation query failed for checkoutId={}; will retry later",
                        checkoutId, e);
            }
        }
    }

    /**
     * Used by the status endpoint on the third-last frontend poll attempt to check
     * Safaricom directly without affecting the 15-minute reconcile() schedule.
     */
    public void queryForPollFallback(String checkoutRequestId) {
        Instant now = Instant.now();
        evictStaleEntries(lastPollQueriedAt, now, POLL_QUERY_COOLDOWN.multipliedBy(4));

        Transaction tx = transactionRepository.findByCheckoutRequestId(checkoutRequestId)
                .orElseThrow(() -> new TransactionNotFoundException(
                        "Transaction not found: " + checkoutRequestId));

        if (tx.getStatus() != Transaction.TransactionStatus.PENDING || isTooYoung(tx)) {
            return;
        }

        if (!tryAcquireSlot(lastPollQueriedAt, checkoutRequestId, now, POLL_QUERY_COOLDOWN)) {
            return;
        }

        try {
            queryTnxStatus(checkoutRequestId);
        } catch (Exception e) {
            // Keep poll responses resilient if Safaricom query times out or fails transiently
            log.warn("Poll fallback STK query failed for checkoutId={}; returning current DB state",
                    checkoutRequestId, e);
        }
    }

    /**
     * Queries Safaricom STK Push Query API for the outcome of checkoutRequestId
     * and passes any finalized result to CallbackService.
     */
    public void queryTnxStatus(String checkoutRequestId) {
        Transaction transaction = transactionRepository.findByCheckoutRequestId(checkoutRequestId)
                .orElseThrow(() -> new TransactionNotFoundException(
                        "Transaction not found: " + checkoutRequestId));

        if (transaction.getStatus() != Transaction.TransactionStatus.PENDING) {
            log.debug("Skipping STK query; transaction already finalized: checkoutId={}, status={}",
                    checkoutRequestId, transaction.getStatus());
            return;
        }

        try {
            String responseBody = callStkQueryApi(checkoutRequestId);
            JsonNode root = objectMapper.readTree(responseBody);

            String responseCode = root.path("ResponseCode").asText(null);
            if (responseCode != null && !"0".equals(responseCode)) {
                log.warn("M-Pesa STK query rejected: checkoutId={}, responseCode={}, desc={}",
                        checkoutRequestId,
                        responseCode,
                        root.path("ResponseDescription").asText(""));
                return;
            }

            JsonNode resultCodeNode = root.get("ResultCode");
            if (resultCodeNode == null || resultCodeNode.isNull() || resultCodeNode.asText().isBlank()) {
                log.debug("No final ResultCode yet for checkoutId={}; remains PENDING",
                        checkoutRequestId);
                return;
            }

            int resultCode = Integer.parseInt(resultCodeNode.asText().trim());
            String resultDesc = root.path("ResultDesc").asText("Resolved via STK query");

            callbackService.processQueryOutcome(checkoutRequestId, resultCode, resultDesc);
        } catch (IOException e) {
            log.warn("Failed to query M-Pesa transaction status for checkoutId={}",
                    checkoutRequestId, e);
        }
    }

    private String callStkQueryApi(String checkoutRequestId) throws IOException {
        String timestamp = MpesaPasswordGenerator.generateTimestamp();
        String password = MpesaPasswordGenerator.generatePassword(
                config.getShortcode(), config.getPasskey(), timestamp);

        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("BusinessShortCode", config.getShortcode());
        payload.put("Password", password);
        payload.put("Timestamp", timestamp);
        payload.put("CheckoutRequestID", checkoutRequestId);

        String token = authService.refreshToken();

        Request request = new Request.Builder()
                .url(config.getBaseUrl() + "/mpesa/stkpushquery/v1/query")
                .post(RequestBody.create(objectMapper.writeValueAsString(payload), JSON))
                .addHeader("Authorization", "Bearer " + token)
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

    private boolean isTooYoung(Transaction tx) {
        return tx.getCreatedAt() != null
                && tx.getCreatedAt().plus(MIN_AGE_BEFORE_QUERY).isAfter(LocalDateTime.now());
    }

    private boolean tryAcquireSlot(
            ConcurrentHashMap<String, Instant> map,
            String key,
            Instant now,
            Duration cooldown
    ) {
        final boolean[] acquired = {false};
        map.compute(key, (id, previous) -> {
            if (previous == null || Duration.between(previous, now).compareTo(cooldown) >= 0) {
                acquired[0] = true;
                return now;
            }
            return previous;
        });
        return acquired[0];
    }

    private void evictStaleEntries(ConcurrentHashMap<String, Instant> map, Instant now, Duration maxAge) {
        for (Map.Entry<String, Instant> entry : map.entrySet()) {
            if (Duration.between(entry.getValue(), now).compareTo(maxAge) > 0) {
                map.remove(entry.getKey(), entry.getValue());
            }
        }
    }
}