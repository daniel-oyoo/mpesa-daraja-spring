package com.daniel.service;

import com.daniel.dto.response.CallbackResponse;
import com.daniel.exception.TransactionNotFoundException;
import com.daniel.model.Transaction;
import com.daniel.repository.TransactionRepository;
import com.daniel.util.InputSanitizer;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/**
 * Callback service responsible for finalizing transaction outcomes from both
 * asynchronous Safaricom callbacks and synchronous STK Push query results.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CallbackService {

    private final TransactionRepository repository;

    /**
     * Processes an incoming Safaricom STK Push callback payload.
     */
    @Transactional
    public void processCallback(CallbackResponse callback) {
        JsonNode stkCallback = callback.getBody().getStkCallback();
        String checkoutId = stkCallback.get("CheckoutRequestID").asText();
        int resultCode = stkCallback.get("ResultCode").asInt();
        String resultDesc = stkCallback.get("ResultDesc").asText();

        String receiptNumber = null;
        if (resultCode == 0 && stkCallback.has("CallbackMetadata")) {
            JsonNode items = stkCallback.get("CallbackMetadata").get("Item");
            if (items != null && items.isArray()) {
                for (JsonNode item : items) {
                    JsonNode nameNode = item.get("Name");
                    JsonNode value = item.get("Value");
                    if (nameNode != null && "MpesaReceiptNumber".equals(nameNode.asText())
                            && value != null && !value.isNull()) {
                        receiptNumber = value.asText();
                    }
                }
            }
        }

        finalizeTransaction(checkoutId, resultCode, resultDesc, receiptNumber, "callback");
    }

    /**
     * Processes a resolved outcome returned by QueryService (STK Push Query API)
     * when a callback was delayed or missed.
     */
    @Transactional
    public void processQueryOutcome(String checkoutRequestId, int resultCode, String resultDesc) {
        finalizeTransaction(checkoutRequestId, resultCode, resultDesc, null, "stk-query");
    }

    private void finalizeTransaction(
            String checkoutId,
            int resultCode,
            String resultDesc,
            String receiptNumber,
            String source
    ) {
        InputSanitizer.sanitizeString(checkoutId, resultDesc, receiptNumber);

        Transaction tx = repository.findByCheckoutRequestId(checkoutId)
                .orElseThrow(() -> new TransactionNotFoundException("Transaction not found: " + checkoutId));

        // Guard against race conditions where either callback or query already finalized this tx
        if (isTransactionFinalized(tx)) {
            log.debug("Ignoring duplicate {} outcome for finalized transaction: checkoutId={}, status={}",
                    source, checkoutId, tx.getStatus());
            return;
        }

        tx.setResultCode(resultCode);
        tx.setResultDesc(resultDesc);

        if (resultCode == 0) {
            if (receiptNumber != null && !receiptNumber.isBlank()) {
                tx.setMpesaReceiptNumber(receiptNumber);
            }
            tx.setStatus(Transaction.TransactionStatus.SUCCESS);
        } else {
            tx.setStatus(mapStatus(resultCode));
        }

        tx.setUpdatedAt(LocalDateTime.now());
        repository.save(tx);

        log.info("Transaction finalized via {}: checkoutId={}, resultCode={}, status={}",
                source, checkoutId, resultCode, tx.getStatus());
    }

    private boolean isTransactionFinalized(Transaction tx) {
        if (tx.getStatus() == null) {
            return false;
        }
        return switch (tx.getStatus()) {
            case SUCCESS, FAILED, CANCELLED, TIMEOUT -> true;
            default -> false;
        };
    }

    private Transaction.TransactionStatus mapStatus(int resultCode) {
        return switch (resultCode) {
            case 1037 -> Transaction.TransactionStatus.CANCELLED;
            case 1032 -> Transaction.TransactionStatus.FAILED;
            case 2001 -> Transaction.TransactionStatus.TIMEOUT;
            default -> Transaction.TransactionStatus.FAILED;
        };
    }
}