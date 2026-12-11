# M-Pesa STK Push Design & Pseudocode

## 1. Authentication & Authorization Rules
* All outgoing M-Pesa requests must be authenticated and authorized before execution.
* Any request that is not authenticated and authorized is dropped before hitting the network.
* Token generation uses HTTP Basic authentication in the format:

```text
Basic <base64(consumerKey:consumerSecret)>
```

* Downstream M-Pesa API calls (STK Push and STK Query) attach the active access token as a Bearer token:

```text
Authorization: Bearer <accessToken>
```

---

## 2. Token Lifecycle (`AuthService`)
`AuthService` is the sole Token Manager responsible for fetching, caching, rotating, and retiring access tokens.

### Lifecycle States
```text
NEW -> WORKING -> EXPIRED -> OLD -> RETIRED
```

* **NEW:** Fresh token received from Safaricom, not yet marked active.
* **WORKING:** Active token in cache used for authorized requests.
* **EXPIRED:** Token past its lifetime or inside the safety expiry buffer.
* **OLD:** Token superseded by a newly fetched token during rotation.
* **RETIRED:** Discarded/invalidated token no longer used.

### Quirk & Buffer Strategy
* A scheduled job runs every **50 minutes** to fetch a new token ahead of expiration, giving buffer time if Safaricom's auth endpoint is slow or temporarily failing.
* Tokens can be cached in memory, Redis, or a database.

### Pseudocode: `AuthService`

```text
SERVICE AuthService (Token Manager)
  STATE:
    cache          // in-memory, Redis, or DB
    currentToken   // string or null
    expiryTime     // timestamp
    state          // NEW | WORKING | EXPIRED | OLD | RETIRED

  // Called by other services whenever a valid token is required
  FUNCTION refreshToken():
    IF NOT authenticated_and_authorized_to_request_token():
      DROP_REQUEST_AND_THROW("Unauthorized token request")

    token = cache.get("mpesa_token")

    IF token == NULL OR isExpired(token) OR isNearExpiry(token, buffer = 60s):
      state = EXPIRED
      RETURN fetchToken()
    ELSE:
      state = WORKING
      cache.put("mpesa_token", token)
      RETURN token

  // Scheduled every 50 minutes to provide failure buffer time
  SCHEDULED(every = 50 minutes)
  FUNCTION scheduledRefreshTokenEveryFiftyMinutes():
    TRY:
      token = fetchToken()
      RETURN token
    CATCH error:
      LOG_WARN("Scheduled 50-minute token refresh failed", error)
      // Keep existing token in cache if still usable; do not crash scheduler

  // Fetches a fresh OAuth token directly from Safaricom using Basic auth
  FUNCTION fetchToken():
    IF NOT has_valid_credentials(consumerKey, consumerSecret):
      DROP_REQUEST_AND_THROW("Missing or invalid auth credentials")

    IF currentToken != NULL:
      state = OLD

    basicHeader = "Basic " + BASE64(consumerKey + ":" + consumerSecret)
    response = HTTP_GET(
      url = baseUrl + "/oauth/v1/generate?grant_type=client_credentials",
      headers = { "Authorization": basicHeader }
    )

    IF response FAILED OR response.body IS NULL:
      state = RETIRED
      THROW("Failed to fetch token from Safaricom")

    token = response.body.access_token
    expiryTime = NOW() + response.body.expires_in

    state = NEW
    state = WORKING
    cache.put("mpesa_token", token, expiryTime)

    // Previous token is now superseded and retired
    previousToken = NULL
    state_of_previous = RETIRED

    RETURN token
```

---

## 3. Push Service (`StkPushService`)
Handles building and sending the STK Push payload to Safaricom, creating the local transaction record, and marking it `PENDING`.

### Pseudocode: `StkPushService`

```text
SERVICE StkPushService
  DEPENDENCIES: AuthService, TransactionRepository, MpesaConfig

  // Core logic that pushes payload to Safaricom, creates transaction, and marks it PENDING
  FUNCTION stkPush(payload):
    IF NOT is_authenticated_and_authorized(payload):
      DROP_REQUEST_AND_THROW("Unauthorized STK push request")

    IF transactionRepository.existsPendingByAccountReference(payload.accountReference):
      THROW DuplicateRequestException(payload.accountReference)

    token = authService.refreshToken()
    IF token IS NULL OR token IS EMPTY:
      DROP_REQUEST_AND_THROW("Missing valid access token")

    mpesaPayload = buildStkPushPayload(payload, config)

    response = HTTP_POST(
      url = config.baseUrl + "/mpesa/stkpush/v1/processrequest",
      headers = {
        "Authorization": "Bearer " + token,
        "Content-Type": "application/json"
      },
      body = mpesaPayload
    )

    IF response FAILED:
      THROW("Safaricom STK push failed")

    tx = NEW Transaction()
    tx.checkoutRequestId = response.CheckoutRequestID
    tx.merchantRequestId = response.MerchantRequestID
    tx.accountReference = payload.accountReference
    tx.phoneNumber = payload.phoneNumber
    tx.amount = payload.amount
    tx.status = PENDING

    transactionRepository.save(tx)
    RETURN response
```

---

## 4. Callback Service (`CallbackService`)
Waits for M-Pesa callback responses and finalizes transaction state. Also accepts resolved query outcomes so finalization logic stays in one place.

### Pseudocode: `CallbackService`

```text
SERVICE CallbackService
  DEPENDENCIES: TransactionRepository

  // Waits for / handles M-Pesa callback response and updates transaction
  FUNCTION processCallback(callback):
    IF callback IS NULL OR callback.body.stkCallback IS NULL:
      DROP_AND_LOG_WARN("Invalid callback payload")
      RETURN

    stkCallback = callback.body.stkCallback
    checkoutId = stkCallback.CheckoutRequestID
    resultCode = stkCallback.ResultCode
    resultDesc = stkCallback.ResultDesc
    receiptNumber = extractReceiptNumber(stkCallback)

    finalizeTransaction(checkoutId, resultCode, resultDesc, receiptNumber)

  // Shared finalization path used by both callbacks and QueryService
  FUNCTION finalizeTransaction(checkoutId, resultCode, resultDesc, receiptNumber):
    // 1. Find transaction
    tx = transactionRepository.findByCheckoutRequestId(checkoutId)
    IF tx IS NULL:
      THROW TransactionNotFoundException(checkoutId)

    // 2. Validate transaction is not already finalized
    IF tx.status IN [SUCCESS, FAILED, CANCELLED, TIMEOUT]:
      RETURN // Idempotent exit; ignore duplicate updates

    // 3. Update status and metadata
    tx.resultCode = resultCode
    tx.resultDesc = resultDesc

    IF resultCode == 0:
      IF receiptNumber != NULL:
        tx.mpesaReceiptNumber = receiptNumber
      tx.status = SUCCESS
    ELSE IF resultCode == 1037:
      tx.status = CANCELLED
    ELSE IF resultCode == 2001:
      tx.status = TIMEOUT
    ELSE:
      tx.status = FAILED

    tx.updatedAt = NOW()

    // 4. Save transaction
    transactionRepository.save(tx)
```

---

## 5. Query Service (`QueryService`)
Checks transaction status directly from Safaricom (not the local DB) when callbacks are slow or delayed, and runs a scheduled reconciliation sweep every 15 minutes.

### Pseudocode: `QueryService`

```text
SERVICE QueryService
  DEPENDENCIES: AuthService, TransactionRepository, CallbackService, MpesaConfig

  // Checks transaction outcome directly from Safaricom rather than local DB
  FUNCTION queryTnxStatus(checkoutReqId):
    IF checkoutReqId IS NULL OR checkoutReqId IS EMPTY:
      DROP_AND_LOG_WARN("Missing CheckoutRequestID")
      RETURN

    tx = transactionRepository.findByCheckoutRequestId(checkoutReqId)
    IF tx IS NULL:
      THROW TransactionNotFoundException(checkoutReqId)

    IF tx.status != PENDING:
      RETURN // Already resolved; no need to query M-Pesa

    token = authService.refreshToken()
    IF token IS NULL OR token IS EMPTY:
      DROP_REQUEST_AND_THROW("Missing valid access token for STK query")

    queryPayload = {
      "BusinessShortCode": config.shortcode,
      "Password": generatedPassword,
      "Timestamp": generatedTimestamp,
      "CheckoutRequestID": checkoutReqId
    }

    response = HTTP_POST(
      url = config.baseUrl + "/mpesa/stkpushquery/v1/query",
      headers = {
        "Authorization": "Bearer " + token,
        "Content-Type": "application/json"
      },
      body = queryPayload
    )

    IF response FAILED OR response.ResponseCode != "0":
      RETURN // Leave transaction PENDING and retry later

    IF response.ResultCode IS NOT NULL:
      callbackService.finalizeTransaction(
        checkoutReqId,
        TO_INT(response.ResultCode),
        response.ResultDesc,
        NULL
      )

  // Every 15 minutes, pick up PENDING transactions and resolve their status
  SCHEDULED(every = 15 minutes)
  FUNCTION reconcile():
    pendingList = transactionRepository.findAllByStatus(PENDING)

    FOR EACH tx IN pendingList:
      IF tx.checkoutRequestId IS NULL:
        CONTINUE

      TRY:
        queryTnxStatus(tx.checkoutRequestId)
      CATCH error:
        LOG_WARN("Reconciliation failed for transaction", tx.checkoutRequestId, error)
```