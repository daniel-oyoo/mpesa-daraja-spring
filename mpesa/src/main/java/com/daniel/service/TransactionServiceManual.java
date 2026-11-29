package com.daniel.service;

import com.daniel.exception.TransactionNotFoundException;
import com.daniel.model.Transaction;
import com.daniel.repository.TransactionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

@Slf4j
@Service
@RequiredArgsConstructor
@Primary 
public class TransactionServiceManual{

    private final TransactionRepository repository;
    //private final TransactionFileRepository transactionFileRepository;

    @Transactional
    public void processCallback(String rawJsonCallback) {
        log.info("Transaction service invoked");
        try {
            // 1. Extract CheckoutRequestID
            String checkoutId = extractJsonValue(rawJsonCallback, "CheckoutRequestID");
            if (checkoutId == null || checkoutId.isEmpty()) {
                throw new IllegalArgumentException("Invalid callback payload: CheckoutRequestID is missing.");
            }

            Transaction tx = repository.findByCheckoutRequestId(checkoutId)
                    .orElseThrow(() -> new TransactionNotFoundException("Transaction not found: " + checkoutId));

            if (isTransactionFinalized(tx)) {
                log.info("Ignoring duplicate callback for finalized transaction: checkoutId={}, status={}",
                        checkoutId, tx.getStatus());
                return;
            }

            // 2. Extract ResultCode
            String resultCodeStr = extractJsonValue(rawJsonCallback, "ResultCode");
            int resultCode = resultCodeStr != null ? Integer.parseInt(resultCodeStr) : -1;

            // 3. Extract ResultDesc
            String resultDesc = extractJsonValue(rawJsonCallback, "ResultDesc");

            tx.setResultCode(resultCode);
            tx.setResultDesc(resultDesc);

            log.info("Result code: {}", resultCode);

            // 4. Check status and extract MpesaReceiptNumber if successful
            if (resultCode == 0) {
                // Check if CallbackMetadata exists and contains MpesaReceiptNumber
                String receiptNumber = extractMpesaReceiptNumber(rawJsonCallback);
                if (receiptNumber != null) {
                    tx.setMpesaReceiptNumber(receiptNumber);
                }
                tx.setStatus(Transaction.TransactionStatus.SUCCESS);
            } else {
                tx.setStatus(mapStatus(resultCode));
            }

            tx.setUpdatedAt(LocalDateTime.now());
            Transaction savedTransaction = repository.save(tx);
            //transactionFileRepository.save(savedTransaction);

            log.info("Callback processed: checkoutId={}, resultCode={}, status={}",
                    checkoutId, resultCode, tx.getStatus());

        } catch (Exception e) {
            log.error("Failed to manually parse raw M-Pesa callback: {}", rawJsonCallback, e);
            throw new RuntimeException("Error processing callback", e);
        }

        log.info("End of transaction service");
    }

    @Transactional
    public void processQueryResult(String checkoutId, int resultCode, String resultDesc) {
        Transaction tx = repository.findByCheckoutRequestId(checkoutId)
                .orElseThrow(() -> new TransactionNotFoundException("Transaction not found: " + checkoutId));
        if (isTransactionFinalized(tx)) {
            return;
        }

        tx.setResultCode(resultCode);
        tx.setResultDesc(resultDesc);
        tx.setStatus(resultCode == 0 ? Transaction.TransactionStatus.SUCCESS : mapStatus(resultCode));
        tx.setUpdatedAt(LocalDateTime.now());
        Transaction savedTransaction = repository.save(tx);
        //transactionFileRepository.save(savedTransaction);
        log.info("STK query reconciled transaction: checkoutId={}, resultCode={}, status={}",
                checkoutId, resultCode, tx.getStatus());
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


    /**
     * Helper method to manually extract a JSON string or numeric value by key name.
     * Looks for patterns like: "KeyName":"Value" or "KeyName":Value
     */
    private String extractJsonValue(String json, String key) {
        String searchKey = "\"" + key + "\"";
        int keyIndex = json.indexOf(searchKey);
        if (keyIndex == -1) {
            return null;
        }

        int colonIndex = json.indexOf(':', keyIndex + searchKey.length());
        if (colonIndex == -1) {
            return null;
        }

        // Find the start of the value (skipping whitespace)
        int valueStart = colonIndex + 1;
        while (valueStart < json.length() && Character.isWhitespace(json.charAt(valueStart))) {
            valueStart++;
        }

        if (valueStart >= json.length()) {
            return null;
        }

        char firstChar = json.charAt(valueStart);

        if (firstChar == '"') {
            // It's a string value
            int valueEnd = json.indexOf('"', valueStart + 1);
            if (valueEnd == -1) {
                return null;
            }
            return json.substring(valueStart + 1, valueEnd);
        } else {
            // It's a number, boolean, or null (delimited by comma, closing brace/bracket, or whitespace)
            int valueEnd = valueStart;
            while (valueEnd < json.length()) {
                char c = json.charAt(valueEnd);
                if (c == ',' || c == '}' || c == ']' || Character.isWhitespace(c)) {
                    break;
                }
                valueEnd++;
            }
            return json.substring(valueStart, valueEnd).trim();
        }
    }

    /**
     * Helper method to specifically locate and parse the MpesaReceiptNumber from the CallbackMetadata items array.
     */
    private String extractMpesaReceiptNumber(String json) {
        String targetName = "MpesaReceiptNumber";
        int nameIndex = json.indexOf("\"" + targetName + "\"");
        if (nameIndex == -1) {
            return null;
        }

        // Look for the "Value" key that appears after the "Name" key within the same item object
        int valueKeyIndex = json.indexOf("\"Value\"", nameIndex);
        if (valueKeyIndex == -1) {
            return null;
        }

        // Extract the value associated with "Value"
        int colonIndex = json.indexOf(':', valueKeyIndex);
        if (colonIndex == -1) {
            return null;
        }

        int valueStart = colonIndex + 1;
        while (valueStart < json.length() && Character.isWhitespace(json.charAt(valueStart))) {
            valueStart++;
        }

        if (valueStart < json.length() && json.charAt(valueStart) == '"') {
            int valueEnd = json.indexOf('"', valueStart + 1);
            if (valueEnd != -1) {
                return json.substring(valueStart + 1, valueEnd);
            }
        } else {
            int valueEnd = valueStart;
            while (valueEnd < json.length()) {
                char c = json.charAt(valueEnd);
                if (c == ',' || c == '}' || c == ']' || Character.isWhitespace(c)) {
                    break;
                }
                valueEnd++;
            }
            return json.substring(valueStart, valueEnd).trim();
        }

        return null;
    }

    private Transaction.TransactionStatus mapStatus(int resultCode) {
        return switch (resultCode) {
            case 1032 -> Transaction.TransactionStatus.CANCELLED;
            case 1037 -> Transaction.TransactionStatus.TIMEOUT;
            default -> Transaction.TransactionStatus.FAILED;
        };
    }
}