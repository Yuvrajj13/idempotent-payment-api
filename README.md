# idempotent-payment-api

An idempotent payment API that prevents double payments from client retries and simultaneous requests using Redis distributed locking, response caching, and transactional PostgreSQL persistence.

## Tech Stack

- **Java 17**
- **Spring Boot 2.7.18** (Spring Web, Spring Data JPA, Spring Data Redis)
- **PostgreSQL 16** (`postgres:16-alpine`)
- **Redis 7** (`redis:7-alpine`)
- **Docker Compose**
- **JUnit 5**

## How to Run

1. Copy `.env.example` to `.env` and set your database credentials:
   ```cmd
   copy .env.example .env
   ```
   Example `.env` values matching `application.properties` local defaults:
   ```env
   POSTGRES_DB=postgres
   POSTGRES_USER=db_user_name
   POSTGRES_PASSWORD=db_password
   ```
2. Build and start the stack:
   ```cmd
   docker compose up -d --build
   ```
3. Wait about a minute for Spring Boot to initialize, then check status:
   ```cmd
   docker compose ps
   ```

> **Notes:**
> - Low-memory settings are configured for lightweight local environments (`JAVA_TOOL_OPTIONS="-Xms64m -Xmx256m -XX:+UseSerialGC"` and container memory limits: `app` `384m`, `postgres` `256m`, `redis` `128m`).
> - `init.sql` creates the `projects` schema and the `payment_sessions` / `payments` tables only on the first Postgres volume initialization. To reset the database volume and re-run `init.sql`, run:
>   ```cmd
>   docker compose down -v
>   ```

## Screenshots

### 1. First payment succeeds
![First payment](docs/screenshots/01-first-payment-200.png)

### 2. Retry with the same Idempotency-Key returns the same transaction
![Retry](docs/screenshots/02-same-key-retry-same-transaction-id.png)

### 3. A different key on a completed session is rejected (409)
![Conflict](docs/screenshots/03-new-key-409-already-completed.png)

### 4. Invalid session returns 404
![Not found](docs/screenshots/04-invalid-session-404.png)

## API

### 1. Create a Payment Session

`POST /api/payment-sessions`

**Response (`200 OK`):**
```json
{
  "paymentSessionId": "ps8fdf1c7f-6ec3-464f-b2c9-4a3851c5db63"
}
```

### 2. Process a Payment

`POST /api/payments`

**Required Header:**
- `Idempotency-Key`: unique client key per logical payment attempt

**Request Body:**
```json
{
  "paymentSessionId": "ps8fdf1c7f-6ec3-464f-b2c9-4a3851c5db63",
  "amount": 99.95,
  "receiver": "merchant-1"
}
```

**Success Response (`200 OK`):**
```json
{
  "transactionId": "84e21121-d402-40da-b538-de0fb31d43d1",
  "status": "Success",
  "errorMessage": null
}
```

**Error Responses (`GlobalExceptionHandler`):**

| Status | Cause | Example Body |
| :--- | :--- | :--- |
| `400 Bad Request` | Missing/blank `Idempotency-Key` header, malformed JSON, blank `paymentSessionId`/`receiver`, or `amount <= 0` | `{"message": "Idempotency-Key header must not be blank"}` |
| `404 Not Found` | `paymentSessionId` does not exist | `{"message": "Invalid session: ps-invalid"}` |
| `409 Conflict` | Session already `COMPLETED`/`FAILED`, or lock polling timed out waiting for a concurrent request | `{"message": "Already transaction is COMPLETED"}` |

## How It Works

1. **Input validation:** `PaymentService.processPaymentWithLockNPollMech` validates the `Idempotency-Key` header and request fields before touching Redis or PostgreSQL.
2. **Redis distributed lock (`SET NX EX`):** `RedisLockService.acquireLock` runs `setIfAbsent("LOCK_PAYMENT_" + sessionId, requestId, 300, TimeUnit.SECONDS)` using a per-request UUID (`requestId`) as the lock owner id.
3. **Polling on contention:** If another request holds the lock, the caller polls Redis (`<sessionId>:<idempotencyKey>`) up to 10 times at 1-second intervals (`waitForTheResponse`). A simultaneous retry with the same `Idempotency-Key` picks up the cached response and returns `200 OK` with the same `transactionId`; a request with a different key times out and receives `409 Conflict`.
4. **Cache check & separate `@Transactional` commit:** The lock holder checks Redis first, then delegates database work to `PaymentTxService.executePayment` (a separate Spring bean so Spring's `@Transactional` proxy commits when the method returns).
5. **Post-commit cache write & atomic Lua unlock:** Only after `PaymentTxService.executePayment` commits does `PaymentService` write the `PaymentResponse` to Redis (10-minute TTL), and finally `RedisLockService.releaseLock` executes an atomic Lua script that deletes the lock key only if its value matches `requestId`.

```mermaid
flowchart TD
    A["POST /api/payments + Idempotency-Key"] --> B{"Validate header & body"}
    B -- Invalid --> C["400 Bad Request"]
    B -- Valid --> D{"Acquire Redis lock<br/>SET NX EX (owner = requestId)"}
    D -- Lock busy --> E["Poll Redis cache<br/>(up to 10 x 1s)"]
    E -- Found --> F["200 OK (same transactionId)"]
    E -- Timeout --> G["409 Conflict"]
    D -- Acquired --> H{"Check Redis cache"}
    H -- Hit --> I["Release lock (Lua)"] --> F
    H -- Miss --> J["PaymentTxService.executePayment()<br/>@Transactional: verify PENDING, save payment, mark COMPLETED"]
    J -- Missing session --> K["Release lock (Lua)"] --> L["404 Not Found"]
    J -- Already COMPLETED/FAILED --> M["Release lock (Lua)"] --> G
    J -- Committed --> N["Write response to Redis (10m TTL)"] --> O["Release lock (Lua)"] --> F
```

## What Changed

- Externalized PostgreSQL and Redis settings in `application.properties` via environment variables with localhost defaults, added `.env.example`, and ignored `.env`, `target/`, `.idea/`, and `*.log` in `.gitignore`.
- Added Docker setup: multi-stage `Dockerfile` (Maven + JRE 17), `docker-compose.yml` (`postgres:16-alpine` with `pg_isready` healthcheck, `redis:7-alpine` with `redis-cli ping` healthcheck, app memory limits), and `init.sql`.
- Switched `PaymentController` to `processPaymentWithLockNPollMech` and removed unused legacy methods and `System.out.println` statements.
- Fixed lock/commit/cache ordering by moving DB work into a separate `@Transactional` bean (`PaymentTxService`), committing before writing to Redis and releasing the lock in `finally`.
- Updated `RedisLockService.releaseLock` to verify owner id atomically with a Redis Lua script.
- Replaced the controller's try/catch wrapper with custom exceptions (`BadPaymentRequestException`, `SessionNotFoundException`, `PaymentConflictException`) and `GlobalExceptionHandler` (`@RestControllerAdvice`) returning `400`, `404`, and `409`.
- Switched `Payment.amount` and `PaymentRequest.amount` from `Double` to `BigDecimal` and added request/header validation.
- Upgraded `pom.xml` to Spring Boot `2.7.18` and Java `17`.
- Added `PaymentConcurrencyIntegrationTest` (JUnit 5 + `ExecutorService` + `CountDownLatch`).

## Tests

The integration tests run real HTTP calls (`TestRestTemplate`) against live PostgreSQL and Redis from Docker Compose.

1. Start Postgres and Redis:
   ```cmd
   docker compose up -d postgres redis
   ```
2. Run the concurrency integration tests:
   ```cmd
   mvnw.cmd -Dtest=PaymentConcurrencyIntegrationTest test
   ```

Latest verified run:
- `PaymentConcurrencyIntegrationTest`: **Tests run: 3, Failures: 0, Errors: 0, Skipped: 0** (`Time elapsed: 42.856 s`, `BUILD SUCCESS`):
  - `test1`: 20 simultaneous requests with the same `Idempotency-Key` -> all 20 return `200 OK` with the same `transactionId`, 1 row in `projects.payments`.
  - `test2`: 20 simultaneous requests with 20 different `Idempotency-Key`s -> 1 returns `200 OK`, 19 return `409 Conflict`, 1 row in `projects.payments`.
  - `test3`: invalid session returns `404 Not Found`, second payment on a `COMPLETED` session with a new key returns `409 Conflict`, and missing `Idempotency-Key` header / invalid body return `400 Bad Request`.

## Known Limitation

If the application crashes after `PaymentTxService.executePayment` commits to PostgreSQL but before the response is written to Redis, a subsequent retry with the same `Idempotency-Key` will see the session as `COMPLETED` and receive `409 Conflict` instead of the original `200 OK` response. Persisting the idempotency key and response payload in PostgreSQL within the same database transaction would eliminate this gap.

Based on nakulmitra/idempotency-design.
