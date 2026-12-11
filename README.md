<p align=center> <img src=mpesa/assets/interaction-flow-diagram.jpg alt=M-Pesa STK Push interaction flow diagram width=480 /> </p>

# M-Pesa Daraja STK Push API

A Spring Boot 3 payment integration for Safaricom Daraja **STK** Push (Lipa Na M-Pesa Online) engineered around explicit token lifecycle management, idempotent transaction finalization, and dual-path status reconciliation when callbacks are delayed or dropped.

> **Design & Pseudocode:** See **[`mpesa/design/pseudocode.md`](./mpesa/design/pseudocode.md)** for full service pseudocode, token lifecycle states (`NEW -> WORKING -> EXPIRED -> OLD -> RETIRED`), and authentication/reconciliation rules .

## Architecture & Service Responsibilities

The backend separates payment concerns into focused services so token rotation, **STK** initiation, callback ingestion, and status recovery do not step on each other:

- `AuthService` (Token Manager): Sole owner of Daraja OAuth tokens and lifecycle transitions (`NEW -> WORKING -> EXPIRED -> OLD -> RETIRED`). Schedules a proactive token refresh every **50 minutes** (`@Scheduled`) to maintain failure buffer time before expiry, and refreshes on demand when missing or within the expiry buffer.
- `StkPushService` (Push Service): Validates/sanitizes input, blocks duplicate `PENDING` requests for the same `accountReference`, obtains a valid token via `AuthService`, sends the **STK** Push request to Daraja, and persists the transaction as `PENDING`.
- `CallbackService` (Callback & Finalization Service): Accepts Safaricom callback payloads asynchronously while returning an immediate `200 OK` acknowledgement so Safaricom does not retry unnecessarily. Centralizes state transitions (`SUCCESS`, `CANCELLED`, `TIMEOUT`, `FAILED`), extracts `MpesaReceiptNumber` safely, and enforces idempotency so already-finalized transactions are never overwritten.
- `QueryService` (**STK** Query & Reconciliation Service): Queries Safaricom's STK Push Query **API** directly rather than relying solely on local DB state:
    * **On-demand poll fallback (`queryForPollFallback`):** Triggered by the status endpoint on the **third-last frontend poll attempt** (`remainingAttempts == 2`) for still-`PENDING` transactions so slow callbacks can be resolved before checkout UI timeout.
    * **Scheduled reconciliation (`reconcile`):** Runs every **15 minutes** to sweep remaining `PENDING` transactions (past a short **PIN**-entry grace window) and resolve outcomes via `CallbackService`.

## Key Engineering Highlights

- **Race-Condition Safety:** Callbacks and **STK** status queries can race; `CallbackService` checks whether a transaction is already finalized inside `@Transactional` before applying any state change.
- **Resilient Polling UX:** The frontend polls `/api/v1/mpesa/stk-push/status/{checkoutId}?remainingAttempts=...` while the backend falls back to a live Daraja query only on the third-last attempt, guarded by a per-`checkoutId` cooldown so duplicate polls do not stampede Safaricom.
- **Null-Safe Payload Handling:** Defensive **JSON** node extraction and null guards around optional metadata fields (such as `MpesaReceiptNumber` on failed/cancelled callbacks) prevent `NullPointerException`s during async callback processing.
- **Protected Application Endpoints + Open Callback Route:** Stateless **HTTP** Basic authentication protects **STK** initiation and status endpoints, while `/api/v1/mpesa/callback` remains open to Safaricom over **HTTPS**.

## Capabilities

- OAuth access-token caching with 50-minute proactive refresh buffer and explicit lifecycle states
- **STK** Push initiation with duplicate `**PENDING**` request protection
- Frontend status polling with third-last-attempt Daraja query fallback + 15-minute scheduled reconciliation
- Idempotent callback and **STK** query finalization (`SUCCESS`, `FAILED`, `CANCELLED`, `TIMEOUT`)
- Bean validation, input sanitization, and consistent **JSON** error responses
- Stateless **HTTP** Basic authentication for application endpoints + OpenAPI / Swagger UI
- H2 for local development and PostgreSQL for Docker deployments
- Unit tests, Spring MockMvc integration tests, and GitHub Actions CI

## Requirements

- Java 21
- Maven 3.9+
- Docker Desktop (optional)
- Daraja sandbox or production credentials

## Configuration

Copy `mpesa/.env.example` to `mpesa/.env` and replace every placeholder. Never commit `.env` or credentials.

Protected endpoints (`/api/v1/mpesa/stk-push` and `/api/v1/mpesa/stk-push/status/**`) use stateless **HTTP** Basic authentication with `API_USERNAME` and `API_PASSWORD`. Use a strong, randomly generated password in shared or production environments. The callback endpoint (`/api/v1/mpesa/callback`) is intentionally unauthenticated because Safaricom invokes it directly—expose it over **HTTPS** and restrict source traffic at your reverse proxy/firewall where possible.

| Variable | Purpose |
|---|---|
| `MPESA_BASE_URL` | Daraja base URL (sandbox or production) |
| `MPESA_CONSUMER_KEY` / `MPESA_CONSUMER_SECRET` | Daraja OAuth credentials used for `Basic` token requests |
| `MPESA_SHORTCODE` / `MPESA_PASSKEY` | Lipa Na M-Pesa Online business shortcode and passkey |
| `API_USERNAME` / `API_PASSWORD` | HTTP Basic credentials for protected API endpoints |
| `DDL_AUTO` | Use `update` locally; use `validate` with managed migrations in production |
## Run Locally

From the `mpesa` directory:

```bash
cp .env.example .env
# Export variables into your shell, then start the service:
mvn spring-boot:run

```

On PowerShell, load variables into the environment (for example with `$env:NAME = "value"`) before running Maven. Local runs default to an in-memory H2 database.

* **Demo UI:** `http://localhost:8080`
* **OpenAPI / Swagger UI:** `http://localhost:8080/swagger-ui/index.html`

### Run With Docker

```bash
docker compose --env-file .env -f docker/docker-compose.yml up --build

```

The Docker Compose setup runs PostgreSQL alongside the application and requires the variables defined in `.env.example`.

## API

### Start an STK Push

```bash
curl -u "$API_USERNAME:$API_PASSWORD" \
  -H "Content-Type: application/json" \
  -X POST http://localhost:8080/api/v1/mpesa/stk-push \
  -d '{
    "phoneNumber": "254712345678",
    "amount": "100.00",
    "accountReference": "ORDER-12345",
    "description": "Payment for Order 12345"
  }'

```

### Read Transaction Status (With Poll Fallback Parameter)

```bash
curl -u "$API_USERNAME:$API_PASSWORD" \
  "http://localhost:8080/api/v1/mpesa/stk-push/status/{checkoutRequestId}?remainingAttempts=2"

```

### Safaricom Callback

`POST /api/v1/mpesa/callback` ingests Safaricom's STK Push callback payload, hands processing to `CallbackService`, and returns `200 OK` with `ResultCode: "0"`. Full request/error schemas are documented in [mpesa/src/main/resources/api-specification.md](https://www.google.com/search?q=mpesa/src/main/resources/api-specification.md).

## Test and Build

Run from the `mpesa` directory:

```bash
mvn clean verify

```

* **Unit tests:** Cover password/timestamp generation, callback state transitions, and finalization logic.
* **Integration tests:** Boot the Spring context with H2 and verify authentication, request handling, and protected transaction status reads.

## CI and GitHub

GitHub Actions runs `mvn -B clean verify` on pushes and pull requests targeting `main`. Before pushing to GitHub:

1. Create an empty GitHub repository.
2. Verify `.env`, build artifacts, and `git diff --check` so no secrets or local files are committed.
3. Push your branch:

```bash
git remote add origin https://github.com/<your-account>/<your-repository>.git
git add .
git commit -m "Add M-Pesa STK Push integration with token lifecycle and reconciliation"
git branch -M main
git push -u origin main

```

## Troubleshooting & Design Notes

* **Architecture & Pseudocode:** [`mpesa/design/pseudocode.md`](https://www.google.com/search?q=./mpesa/design/pseudocode.md)
* **Troubleshooting Guide:** [mpesa/help/HELP.md](https://www.google.com/search?q=mpesa/help/HELP.md)
* **Issue & Fix Log:** [mpesa/help/problems.txt](https://www.google.com/search?q=mpesa/help/problems.txt)

## License

MIT