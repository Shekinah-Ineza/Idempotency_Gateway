# Idempotency Gateway: The Pay-Once Protocol

This project implements FinSafe Transactions Ltd.'s payment idempotency layer in Java. It exposes a REST API that accepts payment requests, stores the first successful response for each `Idempotency-Key`, and safely replays that response for duplicate retries.

The backend uses only the Java standard library so reviewers can run it without Maven or Gradle. A small optional Next.js frontend is included for manual testing.

## Architecture Diagram

```mermaid
sequenceDiagram
    participant Client
    participant API as Java REST API
    participant Store as In-Memory Idempotency Store
    participant Processor as Payment Processor Simulator

    Client->>API: POST /process-payment<br/>Idempotency-Key + JSON body
    API->>API: Validate header and body
    API->>API: Create canonical request hash
    API->>Store: Check Idempotency-Key

    alt Key is new
        API->>Store: Save in-flight record
        API->>Processor: Process payment with 2s delay
        Processor-->>API: Payment response
        API->>Store: Save final status, body, and headers
        API-->>Client: 201 Created, X-Cache-Hit: false
    else Same key and same body
        API->>Store: Wait if original request is still in-flight
        Store-->>API: Return saved response
        API-->>Client: Same status/body, X-Cache-Hit: true
    else Same key and different body
        API-->>Client: 422 Unprocessable Entity
    end
```

## Setup Instructions

### Requirements

- Java 8 or newer
- Node.js 18 or newer, for the convenience scripts and optional Next.js demo

### Run the API

```bash
npm start
```

The API starts at `http://localhost:8080`.

### Run the smoke test

```bash
npm run test:manual
```

### Run the optional Next.js frontend

Open a second terminal after the API is running:

```bash
npm run frontend:install
npm run frontend:dev
```

Then visit `http://localhost:3000`.

## API Documentation

### Health check

```http
GET /health
```

Response:

```json
{
  "status": "ok"
}
```

### Process payment

```http
POST /process-payment
Idempotency-Key: checkout-123
Content-Type: application/json

{
  "amount": 100,
  "currency": "GHS"
}
```

First successful response:

```http
HTTP/1.1 201 Created
X-Cache-Hit: false
Content-Type: application/json; charset=utf-8
```

```json
{
  "status": "success",
  "message": "Charged 100 GHS",
  "transactionId": "generated-uuid",
  "processedAt": "2026-05-23T00:00:00Z"
}
```

Duplicate response with the same key and same body:

```http
HTTP/1.1 201 Created
X-Cache-Hit: true
Content-Type: application/json; charset=utf-8
```

The response body is exactly the same as the first successful response.

Same key with a different body:

```http
HTTP/1.1 422 Unprocessable Entity
Content-Type: application/json; charset=utf-8
```

```json
{
  "status": "error",
  "message": "Idempotency key already used for a different request body."
}
```

## Example Requests

First request:

```bash
curl -i -X POST http://localhost:8080/process-payment \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: order-100" \
  -d "{\"amount\":100,\"currency\":\"GHS\"}"
```

Safe retry:

```bash
curl -i -X POST http://localhost:8080/process-payment \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: order-100" \
  -d "{\"amount\":100,\"currency\":\"GHS\"}"
```

Rejected key reuse:

```bash
curl -i -X POST http://localhost:8080/process-payment \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: order-100" \
  -d "{\"amount\":500,\"currency\":\"GHS\"}"
```

## Design Decisions

- The idempotency store is an in-memory `ConcurrentHashMap`, which keeps the project simple and easy to run locally.
- Each request body is canonicalized and hashed with SHA-256. This allows the API to identify the same payment even if JSON fields arrive in a different order.
- In-flight requests are represented by a `CompletableFuture`. If a duplicate request arrives while the original request is still processing, the duplicate waits for the original future and then returns the saved response.
- The first successful request simulates payment processing with a two-second delay. Replayed duplicate requests skip that delay.
- Failed processing attempts are removed from the store so the client can retry with the same key.

## Developer's Choice: Idempotency Record TTL

Real fintech systems should not keep idempotency keys forever. This implementation adds a configurable time-to-live for completed records. It reduces memory growth and mirrors production systems that usually retain idempotency results for a fixed retry window.

The default TTL is 24 hours. Override it with:

```bash
IDEMPOTENCY_TTL_MILLIS=3600000 npm start
```

## Project Structure

```text
src/main/java/com/finsafe/gateway/IdempotencyGatewayApplication.java  Java REST API
scripts/smoke-test.js                                                Manual behavior test
frontend/                                                            Optional Next.js demo
package.json                                                         Build and run scripts
```
