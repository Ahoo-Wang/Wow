# Wow Quickstart (`bank-service`)

The runnable single-module bank service from the [Wow Quickstart guide](https://wow.ahoo.me/start/quickstart).

## What this proves in ~70 lines of Kotlin

With zero controllers, zero DTO mappers, zero optimistic-locking retry loops, and zero hand-written OpenAPI specs, [`Bank.kt`](src/main/kotlin/me/ahoo/wow/example/quickstart/Bank.kt) and [`Account.kt`](src/main/kotlin/me/ahoo/wow/example/quickstart/Account.kt) give you:

- **Atomic, idempotent writes (`Write`):** `OpenAccount`, `Deposit`, and `Withdraw` with `Wow-Request-Id` deduplication, Bean Validation (`@field:Positive`), and declared domain rejections (`409 bank.account.insufficient-balance`).
- **Auto-generated HTTP API & OpenAPI 3.1 (`Use`):** command routes, state reads, event-stream queries, snapshot queries, and Swagger UI — all derived from the compiled Manifest.
- **Instant in-memory domain tests:** [`AccountSpec.kt`](src/test/kotlin/me/ahoo/wow/example/quickstart/AccountSpec.kt) tests decisions, state evolution, and rejections in milliseconds without Spring or a database; [`BankServerTest.kt`](src/test/kotlin/me/ahoo/wow/example/quickstart/BankServerTest.kt) verifies the full HTTP server.
- **Zero-change persistence switch:** runs in memory locally, or switch to PostgreSQL or MongoDB with a single Spring profile.

## Run locally (JDK 21)

From the repository root:

```bash
./gradlew :quickstart:run
```

The service listens on `http://localhost:8080` (Swagger UI: `http://localhost:8080/swagger-ui.html`). Send commands using the development caller headers:

```bash
ALICE=(-H 'Wow-User: alice' -H 'Wow-Owner: alice' -H 'Content-Type: application/json')

# 1. Open Alice's account
curl -s -X POST http://localhost:8080/bank/account/alice/open-account "${ALICE[@]}" \
  -d '{"owner":"Alice"}'

# 2. Deposit 100 (safe to retry with the same Wow-Request-Id)
curl -s -X POST http://localhost:8080/bank/account/alice/deposit "${ALICE[@]}" \
  -H 'Wow-Request-Id: deposit-1' -d '{"amount":100}'

# 3. Attempt to overdraw -> 409 bank.account.insufficient-balance (RFC 9457 Problem)
curl -s -X POST http://localhost:8080/bank/account/alice/withdraw "${ALICE[@]}" \
  -d '{"amount":150}'

# 4. Read current state & full event history
curl -s http://localhost:8080/bank/account/alice/state "${ALICE[@]}"
curl -s http://localhost:8080/bank/account/alice/state/trace "${ALICE[@]}"
```

### Run on PostgreSQL or MongoDB

```bash
./gradlew :quickstart:run --args='--spring.profiles.active=postgres'
./gradlew :quickstart:run --args='--spring.profiles.active=mongo'
```

### Run tests & Manifest compatibility check

```bash
./gradlew :quickstart:check
```

## Learn more

- [Quickstart Guide](https://wow.ahoo.me/start/quickstart) — step-by-step walkthrough and standalone Gradle setup
- [Write an Aggregate](https://wow.ahoo.me/guide/aggregates) — commands, decisions, services, and state evolution
- [Test Domain Code](https://wow.ahoo.me/guide/testing) — `aggregateSpec`, `sagaSpec`, and contract tests
- [Wow eShop](../eshop) — full 5-context microservices showcase with Kafka, ClickHouse, and React UI
