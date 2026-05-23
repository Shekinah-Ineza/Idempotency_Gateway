package com.finsafe.gateway;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

public class IdempotencyGatewayApplication {
    private static final int PORT = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
    private static final long PAYMENT_DELAY_MILLIS = 2_000L;
    private static final long RECORD_TTL_MILLIS = Long.parseLong(System.getenv().getOrDefault("IDEMPOTENCY_TTL_MILLIS", "86400000"));
    private static final ConcurrentHashMap<String, IdempotencyRecord> IDEMPOTENCY_STORE = new ConcurrentHashMap<String, IdempotencyRecord>();

    public static void main(String[] args) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        server.createContext("/process-payment", new PaymentHandler());
        server.createContext("/health", new HealthHandler());
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        System.out.println("Idempotency Gateway running on http://localhost:" + PORT);
    }

    private static final class PaymentHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 204, "", null, false);
                return;
            }

            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                send(exchange, 405, jsonError("Only POST is supported."), null, false);
                return;
            }

            String idempotencyKey = firstHeader(exchange.getRequestHeaders(), "Idempotency-Key");
            if (idempotencyKey == null || idempotencyKey.trim().isEmpty()) {
                send(exchange, 400, jsonError("Idempotency-Key header is required."), null, false);
                return;
            }

            String rawBody = readBody(exchange.getRequestBody());
            Map<String, String> payload;
            String requestHash;
            try {
                payload = JsonSupport.parseFlatObject(rawBody);
                requestHash = sha256(JsonSupport.canonicalize(payload));
                validatePayload(payload);
            } catch (IllegalArgumentException ex) {
                send(exchange, 400, jsonError(ex.getMessage()), null, false);
                return;
            }

            cleanupExpiredRecords();

            IdempotencyRecord newRecord = new IdempotencyRecord(requestHash);
            IdempotencyRecord record = IDEMPOTENCY_STORE.putIfAbsent(idempotencyKey, newRecord);
            boolean owner = false;
            if (record == null) {
                record = newRecord;
                owner = true;
            }

            if (!record.requestHash.equals(requestHash)) {
                send(exchange, 422, jsonError("Idempotency key already used for a different request body."), null, false);
                return;
            }

            if (owner) {
                try {
                    StoredResponse response = processPayment(payload);
                    record.response.complete(response);
                } catch (Exception ex) {
                    IDEMPOTENCY_STORE.remove(idempotencyKey, record);
                    record.response.completeExceptionally(ex);
                }
            }

            try {
                StoredResponse response = record.response.get();
                send(exchange, response.statusCode, response.body, response.headers, !owner);
            } catch (Exception ex) {
                send(exchange, 500, jsonError("Payment processing failed."), null, false);
            }
        }
    }

    private static StoredResponse processPayment(Map<String, String> payload) throws InterruptedException {
        Thread.sleep(PAYMENT_DELAY_MILLIS);
        String amount = payload.get("amount");
        String currency = payload.get("currency").toUpperCase(Locale.ROOT);
        String body = "{"
                + "\"status\":\"success\","
                + "\"message\":\"Charged " + JsonSupport.escape(amount) + " " + JsonSupport.escape(currency) + "\","
                + "\"transactionId\":\"" + UUID.randomUUID().toString() + "\","
                + "\"processedAt\":\"" + Instant.now().toString() + "\""
                + "}";
        Map<String, String> headers = new LinkedHashMap<String, String>();
        headers.put("X-Cache-Hit", "false");
        headers.put("X-Idempotency-Ttl-Millis", String.valueOf(RECORD_TTL_MILLIS));
        return new StoredResponse(201, body, headers);
    }

    private static void validatePayload(Map<String, String> payload) {
        String amount = payload.get("amount");
        String currency = payload.get("currency");
        if (amount == null || amount.trim().isEmpty()) {
            throw new IllegalArgumentException("Payment amount is required.");
        }
        if (currency == null || currency.trim().isEmpty()) {
            throw new IllegalArgumentException("Payment currency is required.");
        }
        try {
            double parsedAmount = Double.parseDouble(amount);
            if (parsedAmount <= 0) {
                throw new IllegalArgumentException("Payment amount must be greater than zero.");
            }
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Payment amount must be numeric.");
        }
        if (!currency.matches("[A-Za-z]{3}")) {
            throw new IllegalArgumentException("Payment currency must be a 3-letter ISO code.");
        }
    }

    private static void cleanupExpiredRecords() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, IdempotencyRecord> entry : IDEMPOTENCY_STORE.entrySet()) {
            IdempotencyRecord record = entry.getValue();
            if (record.response.isDone() && now - record.createdAtMillis > RECORD_TTL_MILLIS) {
                IDEMPOTENCY_STORE.remove(entry.getKey(), record);
            }
        }
    }

    private static void send(HttpExchange exchange, int statusCode, String body, Map<String, String> extraHeaders, boolean cacheHit) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "application/json; charset=utf-8");
        headers.set("Access-Control-Allow-Origin", "*");
        headers.set("Access-Control-Allow-Methods", "POST, OPTIONS");
        headers.set("Access-Control-Allow-Headers", "Content-Type, Idempotency-Key");
        headers.set("X-Cache-Hit", String.valueOf(cacheHit));
        if (extraHeaders != null) {
            for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
                headers.set(entry.getKey(), entry.getValue());
            }
        }
        if (cacheHit) {
            headers.set("X-Cache-Hit", "true");
        }
        exchange.sendResponseHeaders(statusCode, bytes.length);
        OutputStream outputStream = exchange.getResponseBody();
        outputStream.write(bytes);
        outputStream.close();
    }

    private static String readBody(InputStream inputStream) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(inputStream, StandardCharsets.UTF_8));
        StringBuilder builder = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            builder.append(line);
        }
        return builder.toString();
    }

    private static String firstHeader(Headers headers, String name) {
        List<String> values = headers.get(name);
        if (values == null || values.isEmpty()) {
            return null;
        }
        return values.get(0);
    }

    private static String jsonError(String message) {
        return "{\"status\":\"error\",\"message\":\"" + JsonSupport.escape(message) + "\"}";
    }

    private static String sha256(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : hash) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to hash request body.", ex);
        }
    }

    private static final class IdempotencyRecord {
        private final String requestHash;
        private final long createdAtMillis = System.currentTimeMillis();
        private final CompletableFuture<StoredResponse> response = new CompletableFuture<StoredResponse>();

        private IdempotencyRecord(String requestHash) {
            this.requestHash = requestHash;
        }
    }

    private static final class StoredResponse {
        private final int statusCode;
        private final String body;
        private final Map<String, String> headers;

        private StoredResponse(int statusCode, String body, Map<String, String> headers) {
            this.statusCode = statusCode;
            this.body = body;
            this.headers = headers;
        }
    }

    private static final class HealthHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            send(exchange, 200, "{\"status\":\"ok\"}", null, false);
        }
    }

    private static final class JsonSupport {
        private static Map<String, String> parseFlatObject(String json) {
            if (json == null || json.trim().isEmpty()) {
                throw new IllegalArgumentException("JSON request body is required.");
            }
            Parser parser = new Parser(json);
            return parser.parseObject();
        }

        private static String canonicalize(Map<String, String> payload) {
            List<String> keys = new ArrayList<String>(payload.keySet());
            Collections.sort(keys);
            StringBuilder builder = new StringBuilder("{");
            for (int i = 0; i < keys.size(); i++) {
                if (i > 0) {
                    builder.append(",");
                }
                String key = keys.get(i);
                builder.append("\"").append(escape(key)).append("\":\"").append(escape(payload.get(key))).append("\"");
            }
            return builder.append("}").toString();
        }

        private static String escape(String value) {
            return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"");
        }
    }

    private static final class Parser {
        private final String input;
        private int index = 0;

        private Parser(String input) {
            this.input = input;
        }

        private Map<String, String> parseObject() {
            Map<String, String> result = new LinkedHashMap<String, String>();
            skipWhitespace();
            expect('{');
            skipWhitespace();
            if (peek() == '}') {
                index++;
                return result;
            }
            while (index < input.length()) {
                skipWhitespace();
                String key = parseString();
                skipWhitespace();
                expect(':');
                skipWhitespace();
                String value = parseValue();
                result.put(key, value);
                skipWhitespace();
                char next = peek();
                if (next == ',') {
                    index++;
                    continue;
                }
                if (next == '}') {
                    index++;
                    skipWhitespace();
                    if (index != input.length()) {
                        throw new IllegalArgumentException("Unexpected content after JSON object.");
                    }
                    return result;
                }
                throw new IllegalArgumentException("Invalid JSON object.");
            }
            throw new IllegalArgumentException("Invalid JSON object.");
        }

        private String parseString() {
            expect('"');
            StringBuilder builder = new StringBuilder();
            while (index < input.length()) {
                char current = input.charAt(index++);
                if (current == '"') {
                    return builder.toString();
                }
                if (current == '\\') {
                    if (index >= input.length()) {
                        throw new IllegalArgumentException("Invalid JSON string escape.");
                    }
                    char escaped = input.charAt(index++);
                    if (escaped == '"' || escaped == '\\' || escaped == '/') {
                        builder.append(escaped);
                    } else if (escaped == 'n') {
                        builder.append('\n');
                    } else if (escaped == 't') {
                        builder.append('\t');
                    } else {
                        throw new IllegalArgumentException("Unsupported JSON string escape.");
                    }
                } else {
                    builder.append(current);
                }
            }
            throw new IllegalArgumentException("Unterminated JSON string.");
        }

        private String parseValue() {
            char current = peek();
            if (current == '"') {
                return parseString();
            }
            int start = index;
            while (index < input.length()) {
                current = input.charAt(index);
                if (current == ',' || current == '}' || Character.isWhitespace(current)) {
                    break;
                }
                index++;
            }
            if (start == index) {
                throw new IllegalArgumentException("Invalid JSON value.");
            }
            return input.substring(start, index);
        }

        private void expect(char expected) {
            if (peek() != expected) {
                throw new IllegalArgumentException("Invalid JSON request body.");
            }
            index++;
        }

        private char peek() {
            if (index >= input.length()) {
                throw new IllegalArgumentException("Unexpected end of JSON request body.");
            }
            return input.charAt(index);
        }

        private void skipWhitespace() {
            while (index < input.length() && Character.isWhitespace(input.charAt(index))) {
                index++;
            }
        }
    }
}
