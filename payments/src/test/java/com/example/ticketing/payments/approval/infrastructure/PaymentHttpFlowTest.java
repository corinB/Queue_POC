package com.example.ticketing.payments.approval.infrastructure;

import com.example.ticketing.payments.PaymentsApplication;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "PAYMENTS_TEST_DATABASE_URL", matches = ".+")
class PaymentHttpFlowTest {
    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();

    @Test
    @DisplayName("응답이 유실된 승인과 전액 환불을 원래 작업으로 확정하고 중복과 충돌을 구분한다")
    void reconcilesApprovalAndPersistsRefund() throws Exception {
        AtomicInteger sentApprovals = new AtomicInteger();
        AtomicInteger sentRefunds = new AtomicInteger();
        AtomicReference<String> approvalKey = new AtomicReference<>();
        String order = "order-" + UUID.randomUUID();
        String pgKey = "pg-" + UUID.randomUUID();
        HttpServer pg = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        pg.createContext("/internal/v1/transactions/" + pgKey, exchange -> {
            String path = exchange.getRequestURI().getPath();
            String id = path.substring(path.lastIndexOf('/') + 1);
            boolean put = exchange.getRequestMethod().equals("PUT");
            Instant now = Instant.now();
            String identity = "\"pgPaymentKey\":\"" + pgKey + "\",\"orderId\":\"" + order + "\",\"amountInWon\":30000";
            if (path.contains("/approvals/")) {
                if (put) {
                    exchange.getRequestBody().readAllBytes();
                    approvalKey.set(id);
                    sentApprovals.incrementAndGet();
                    respond(exchange, 503, "{}");
                } else if (id.equals(approvalKey.get())) {
                    respond(exchange, 200, "{" + identity + ",\"approvalKey\":\"" + id + "\",\"status\":\"APPROVED\",\"decidedAt\":\"" + now + "\"}");
                } else {
                    respond(exchange, 404, "{}");
                }
            } else if (path.contains("/refunds/")) {
                if (put) {
                    exchange.getRequestBody().readAllBytes();
                    sentRefunds.incrementAndGet();
                }
                respond(exchange, 200, "{" + identity + ",\"refundId\":\"" + id + "\",\"approvalKey\":\""
                        + approvalKey.get() + "\",\"status\":\"APPROVED\",\"decidedAt\":\"" + now + "\"}");
            } else {
                respond(exchange, 200, "{" + identity + ",\"authenticatedAt\":\"" + now + "\"}");
            }
        });
        pg.start();
        try (ConfigurableApplicationContext app = new SpringApplicationBuilder(PaymentsApplication.class)
                .run("--server.port=0", "--spring.datasource.url=" + System.getenv("PAYMENTS_TEST_DATABASE_URL"),
                        "--payments.pg.base-url=http://127.0.0.1:" + pg.getAddress().getPort(), "--payments.work.interval-ms=50")) {
            String server = "http://127.0.0.1:" + app.getEnvironment().getProperty("local.server.port");
            String base = server + "/internal/v1/payments/" + order;
            String deadline = Instant.now().plusSeconds(20).toString();
            String approvalInput = """
                    {"pgPaymentKey":"%s","amountInWon":30000,"purchaseDeadline":"%s"}
                    """.formatted(pgKey, deadline);
            String approvalUri = base + "/approval-attempts/" + UUID.randomUUID();
            assertBadRequest(put(approvalUri, approvalInput.replace("30000", "0")));
            HttpResponse<String> accepted = put(approvalUri, approvalInput);
            assertEquals(202, accepted.statusCode(), accepted.body());
            assertTrue(accepted.headers().firstValue("Location").orElseThrow().contains("approval-attempts"));
            JsonNode approved = awaitStatus(approvalUri, "APPROVED");
            assertEquals(approvalKey.get(), approved.get("approvalKey").asText());
            assertTrue(approved.hasNonNull("firstSentAt"));
            assertEquals(200, put(approvalUri, approvalInput).statusCode());
            assertEquals(409, put(approvalUri, approvalInput.replace("30000", "20000")).statusCode());
            assertEquals(1, sentApprovals.get());

            String cutOff = Instant.now().minusSeconds(1).toString();
            String refundInput = """
                    {"pgPaymentKey":"%s","amountInWon":30000,"acceptedAt":"%s","refundCutoff":"%s"}
                    """.formatted(pgKey, cutOff, cutOff);
            String refundUri = base + "/refunds/" + UUID.randomUUID();
            assertBadRequest(put(refundUri, refundInput.replace("\"pgPaymentKey\":\"" + pgKey + "\"", "\"pgPaymentKey\":\" \"")));
            assertEquals(202, put(refundUri, refundInput).statusCode());
            assertEquals(30000, awaitStatus(refundUri, "APPROVED").get("amountInWon").asInt());
            assertEquals(200, put(refundUri, refundInput).statusCode());
            assertEquals(409, put(base + "/refunds/" + UUID.randomUUID(), refundInput).statusCode());
            assertEquals(1, sentRefunds.get());

            HttpResponse<String> inspected = http.send(HttpRequest.newBuilder(URI.create(server + "/ops/v1/payments/" + order))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, inspected.statusCode());
            JsonNode ops = json.readTree(inspected.body());
            assertEquals(1, ops.get("attempts").get(0).get("actualLookupCount").asInt());
            assertEquals(0, ops.get("attempts").get(0).get("inconclusiveLookupCount").asInt());
            assertEquals(0, ops.get("refunds").get(0).get("actualLookupCount").asInt());

            String stoppedAttempt = base + "/approval-attempts/" + UUID.randomUUID();
            String stopInput = approvalInput.replace("}", ",\"stopIfAbsent\":true}");
            HttpResponse<String> stopped = put(stoppedAttempt, stopInput);
            assertEquals(200, stopped.statusCode(), stopped.body());
            assertEquals("NOT_SENT", json.readTree(stopped.body()).get("status").asText());
            assertEquals("NOT_SENT", json.readTree(put(stoppedAttempt, approvalInput).body()).get("status").asText());
            assertEquals(1, sentApprovals.get());
        } finally {
            pg.stop(0);
        }
    }

    private HttpResponse<String> put(String uri, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(uri)).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private void assertBadRequest(HttpResponse<String> response) throws Exception {
        assertEquals(400, response.statusCode(), response.body());
        JsonNode error = json.readTree(response.body());
        assertEquals("BAD_REQUEST", error.get("code").asText());
        assertEquals("결제 요청의 값 또는 형식이 올바르지 않습니다", error.get("message").asText());
    }

    private JsonNode awaitStatus(String uri, String expected) throws Exception {
        Instant limit = Instant.now().plusSeconds(7);
        JsonNode result;
        do {
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(uri)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), response.body());
            result = json.readTree(response.body());
            if (expected.equals(result.get("status").asText())) {
                return result;
            }
            Thread.sleep(50);
        } while (Instant.now().isBefore(limit));
        assertEquals(expected, result.get("status").asText(), result.toString());
        return result;
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
