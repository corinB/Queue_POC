package com.example.ticketing.payments.approval.infrastructure;

import com.example.ticketing.payments.PaymentsApplication;
import com.example.ticketing.payments.approval.application.PaymentWork;
import com.example.ticketing.payments.approval.application.PaymentWorkStore;
import com.example.ticketing.payments.approval.application.PaymentWorker;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.example.ticketing.payments.approval.application.PaymentWork.Kind.APPROVAL;

@EnabledIfEnvironmentVariable(named = "PAYMENTS_TEST_DATABASE_URL", matches = ".+")
class PaymentHttpFlowTest {
    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();

    @Test
    @DisplayName("같은 승인 PUT으로 최초 확정 결과를 반환한다")
    void returnsFirstApprovalFromSamePut() throws Exception {
        String order = "order-" + UUID.randomUUID();
        String pgKey = "pg-" + UUID.randomUUID();
        var mutations = new AtomicInteger();
        var lookups = new AtomicInteger();
        HttpServer pg = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        pg.createContext("/internal/v1/transactions/" + pgKey, exchange -> {
            String path = exchange.getRequestURI().getPath();
            String identity = "\"pgPaymentKey\":\"" + pgKey + "\",\"orderId\":\"" + order + "\",\"amountInWon\":30000";
            if (!path.contains("/approvals/")) {
                respond(exchange, 200, "{" + identity + ",\"authenticatedAt\":\"" + Instant.now() + "\"}");
            } else if (exchange.getRequestMethod().equals("PUT")) {
                exchange.getRequestBody().readAllBytes();
                mutations.incrementAndGet();
                String key = path.substring(path.lastIndexOf('/') + 1);
                respond(exchange, 200, "{" + identity + ",\"approvalKey\":\"" + key
                        + "\",\"status\":\"APPROVED\",\"decidedAt\":\"" + Instant.now() + "\"}");
            } else {
                lookups.incrementAndGet();
                respond(exchange, 404, "{}");
            }
        });
        pg.start();
        try (var app = new SpringApplicationBuilder(PaymentsApplication.class)
                .run("--server.port=0", "--spring.datasource.url=" + System.getenv("PAYMENTS_TEST_DATABASE_URL"),
                        "--payments.pg.base-url=http://127.0.0.1:" + pg.getAddress().getPort(),
                        "--payments.approval.mode=inline", "--payments.work.interval-ms=3600000")) {
            String base = "http://127.0.0.1:" + app.getEnvironment().getProperty("local.server.port");
            String attempt = base + "/internal/v1/payments/" + order + "/approval-attempts/" + UUID.randomUUID();
            var store = app.getBean(PaymentWorkStore.class);
            var other = new PaymentWork.Request(APPROVAL, UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                    "other-pg-key", 30_000, Instant.now(), Instant.now().plusSeconds(30));
            store.accept(other, Instant.now().minusSeconds(10), false);
            String input = """
                    {"pgPaymentKey":"%s","amountInWon":30000,"purchaseDeadline":"%s"}
                    """.formatted(pgKey, Instant.now().plusSeconds(30));
            try {
                HttpResponse<String> response = put(attempt, input);
                assertEquals(200, response.statusCode(), response.body());
                JsonNode approval = json.readTree(response.body());
                assertEquals("APPROVED", approval.path("status").asText());
                assertTrue(approval.hasNonNull("firstSentAt"));
                assertEquals(1, mutations.get());
                assertEquals(0, lookups.get());
                assertEquals(PaymentWork.Status.ACCEPTED, store.find(APPROVAL, other.orderId(), other.id()).orElseThrow().status());
            } finally {
                var jdbc = app.getBean(JdbcClient.class);
                jdbc.sql("DELETE FROM payment_receipt WHERE work_key = ?").param(other.key()).update();
                jdbc.sql("DELETE FROM payment_order WHERE order_id = ?").param(other.orderId()).update();
            }
        } finally {
            pg.stop(0);
        }
    }

    @ParameterizedTest(name = "요청 스레드가 먼저 작업을 확보함 = {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("스케줄러와 같은 승인 작업을 경쟁해도 PG 본문을 한 번만 보낸다")
    void sharesLeaseWithScheduledWorker(boolean inlineFirst) throws Exception {
        String order = UUID.randomUUID().toString();
        String pgKey = UUID.randomUUID().toString();
        String attempt = UUID.randomUUID().toString();
        var authReached = new CountDownLatch(1);
        var allowAuth = new CountDownLatch(1);
        var approvalReached = new CountDownLatch(1);
        var allowApproval = new CountDownLatch(1);
        var authentications = new AtomicInteger();
        var mutations = new AtomicInteger();
        HttpServer pg = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        pg.createContext("/internal/v1/transactions/" + pgKey, exchange -> {
            String identity = "\"pgPaymentKey\":\"" + pgKey + "\",\"orderId\":\"" + order + "\",\"amountInWon\":30000";
            if (exchange.getRequestMethod().equals("PUT")) {
                exchange.getRequestBody().readAllBytes();
                mutations.incrementAndGet();
                approvalReached.countDown();
                waitFor(allowApproval);
                String path = exchange.getRequestURI().getPath();
                respond(exchange, 200, "{" + identity + ",\"approvalKey\":\"" + path.substring(path.lastIndexOf('/') + 1)
                        + "\",\"status\":\"APPROVED\",\"decidedAt\":\"" + Instant.now() + "\"}");
            } else {
                authentications.incrementAndGet();
                authReached.countDown();
                waitFor(allowAuth);
                respond(exchange, 200, "{" + identity + ",\"authenticatedAt\":\"" + Instant.now() + "\"}");
            }
        });
        pg.start();
        try (var app = new SpringApplicationBuilder(PaymentsApplication.class)
                .run("--server.port=0", "--spring.datasource.url=" + System.getenv("PAYMENTS_TEST_DATABASE_URL"),
                        "--payments.pg.base-url=http://127.0.0.1:" + pg.getAddress().getPort(),
                        "--payments.pg.call-timeout=20s", "--payments.approval.mode=inline", "--payments.work.interval-ms=3600000")) {
            String path = "/internal/v1/payments/" + order + "/approval-attempts/" + attempt;
            String uri = "http://127.0.0.1:" + app.getEnvironment().getProperty("local.server.port") + path;
            Instant now = Instant.now();
            Instant cutoff = now.plusSeconds(60);
            String input = """
                    {"pgPaymentKey":"%s","amountInWon":30000,"purchaseDeadline":"%s"}
                    """.formatted(pgKey, cutoff);
            var worker = app.getBean(PaymentWorker.class);
            var store = app.getBean(PaymentWorkStore.class);
            CompletableFuture<HttpResponse<String>> firstPut = null;
            CompletableFuture<Void> firstWorker = null;
            if (inlineFirst) {
                firstPut = http.sendAsync(putRequest(uri, input), HttpResponse.BodyHandlers.ofString());
            } else {
                store.accept(new PaymentWork.Request(APPROVAL, order, attempt, pgKey, 30_000, now, cutoff), now, false);
                firstWorker = CompletableFuture.runAsync(worker::runOnce);
            }
            try {
                waitFor(authReached);
                JsonNode beforeSend = lockedReceipt(app, order, attempt);
                assertEquals("ACCEPTED", beforeSend.path("status").asText());
                assertTrue(beforeSend.hasNonNull("lease_token"));
                if (inlineFirst) {
                    worker.runOnce();
                }
                var duplicate = put(uri, input);
                assertEquals(202, duplicate.statusCode(), duplicate.body());
                assertEquals(path, duplicate.headers().firstValue("Location").orElseThrow());
                var stop = put(uri, input.strip().replace("}", ",\"stopIfAbsent\":true}"));
                assertEquals(202, stop.statusCode(), stop.body());
                assertEquals(beforeSend, lockedReceipt(app, order, attempt));
                allowAuth.countDown();

                waitFor(approvalReached);
                JsonNode inFlight = lockedReceipt(app, order, attempt);
                assertEquals("CONFIRMING_TRANSMISSION", inFlight.path("status").asText());
                assertEquals(beforeSend.path("lease_token"), inFlight.path("lease_token"));
                assertTrue(inFlight.hasNonNull("publication_attempt_at"));
                allowApproval.countDown();

                if (inlineFirst) {
                    var result = firstPut.get(10, TimeUnit.SECONDS);
                    assertEquals(200, result.statusCode(), result.body());
                    assertEquals("APPROVED", json.readTree(result.body()).path("status").asText());
                } else {
                    firstWorker.get(10, TimeUnit.SECONDS);
                }
                var replay = put(uri, input);
                assertEquals(200, replay.statusCode(), replay.body());
                assertEquals("APPROVED", json.readTree(replay.body()).path("status").asText());
                assertEquals(1, authentications.get());
                assertEquals(1, mutations.get());
            } finally {
                allowAuth.countDown();
                allowApproval.countDown();
            }
        } finally {
            pg.stop(0);
        }
    }

    private JsonNode lockedReceipt(ConfigurableApplicationContext app, String order, String attempt) {
        var jdbc = app.getBean(JdbcClient.class);
        var tx = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
        String row = tx.execute(transaction -> jdbc.sql("""
                SELECT json_build_object('lease_token', r.lease_token, 'status', r.payload::jsonb->>'status',
                        'publication_attempt_at', r.payload::jsonb->>'publicationAttemptAt')::text
                FROM payment_receipt r JOIN payment_order o ON r.order_id = o.order_id
                WHERE r.work_key = ? AND o.order_id = ? FOR UPDATE OF r, o NOWAIT
                """).params(APPROVAL.key(attempt), order).query(String.class).single());
        assertNotNull(row);
        return json.readTree(row);
    }

    private static void waitFor(CountDownLatch latch) {
        try {
            assertTrue(latch.await(8, TimeUnit.SECONDS), "PG test gate was not reached");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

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
        return http.send(putRequest(uri, body), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest putRequest(String uri, String body) {
        return HttpRequest.newBuilder(URI.create(uri)).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body)).build();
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
