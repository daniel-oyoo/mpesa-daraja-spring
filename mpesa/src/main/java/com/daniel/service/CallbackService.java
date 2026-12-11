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

@Slf4j
@Service
@RequiredArgsConstructor
public class CallbackService {

    private final TransactionRepository repository;

    @Transactional
    public void processCallback(CallbackResponse callback) {
        if (callback == null || callback.getBody() == null) {
            log.warn("Callback payload or body is null; skipping");
            return;
        }

        JsonNode stkCallback = callback.getBody().getStkCallback();
        if (stkCallback == null || stkCallback.isMissingNode() || stkCallback.isNull()) {
            log.warn("stkCallback object is missing or null in callback payload");
            return;
        }

        String checkoutId = readText(stkCallback, "CheckoutRequestID");
        if (checkoutId == null || checkoutId.isBlank()) {
            log.warn("Callback missing CheckoutRequestID; skipping");
            return;
        }

        JsonNode resultCodeNode = stkCallback.path("ResultCode");
        if (!resultCodeNode.canConvertToInt() && !resultCodeNode.isInt()) {
            log.warn("Callback has invalid or missing ResultCode for checkoutId={}: {}",
                    checkoutId, resultCodeNode);
            return;
        }
        int resultCode = resultCodeNode.asInt();
        String resultDesc = readText(stkCallback, "ResultDesc");

        String receiptNumber = null;
        if (resultCode == 0) {
            JsonNode items = stkCallback.path("CallbackMetadata").path("Item");
            if (items.isArray()) {
                for (JsonNode item : items) {
                    String name = readText(item, "Name");
                    if ("MpesaReceiptNumber".equals(name)) {
                        receiptNumber = readText(item, "Value");
                        break;
                    }
                }
            }
        }

        finalizeTransaction(checkoutId, resultCode, resultDesc, receiptNumber, "callback");
    }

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
        String safeCheckoutId = sanitizeIfPresent(checkoutId);
        String safeResultDesc = sanitizeIfPresent(resultDesc);
        String safeReceiptNumber = sanitizeIfPresent(receiptNumber);

        if (safeCheckoutId == null || safeCheckoutId.isBlank()) {
            log.warn("Cannot finalize {} outcome without CheckoutRequestID", source);
            return;
        }

        Transaction tx = repository.findByCheckoutRequestId(safeCheckoutId)
                .orElseThrow(() -> new TransactionNotFoundException("Transaction not found: " + safeCheckoutId));

        if (isTransactionFinalized(tx)) {
            log.debug("Ignoring duplicate {} outcome for finalized transaction: checkoutId={}, status={}",
                    source, safeCheckoutId, tx.getStatus());
            return;
        }

        tx.setResultCode(resultCode);
        if (safeResultDesc != null) {
            tx.setResultDesc(safeResultDesc);
        }

        if (resultCode == 0) {
            if (safeReceiptNumber != null && !safeReceiptNumber.isBlank()) {
                tx.setMpesaReceiptNumber(safeReceiptNumber);
            }
            tx.setStatus(Transaction.TransactionStatus.SUCCESS);
        } else {
            tx.setStatus(mapStatus(resultCode));
        }

        tx.setUpdatedAt(LocalDateTime.now());
        repository.save(tx);

        log.info("Transaction finalized via {}: checkoutId={}, resultCode={}, status={}",
                source, safeCheckoutId, resultCode, tx.getStatus());
    }

    private String readText(JsonNode node, String fieldName) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        JsonNode target = node.path(fieldName);
        if (target.isMissingNode() || target.isNull()) {
            return null;
        }
        String value = target.asText();
        return "null".equalsIgnoreCase(value) ? null : value;
    }

    private String sanitizeIfPresent(String value) {
        if (value == null) {
            return null;
        }
        InputSanitizer.sanitizeString(value);
        return value;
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