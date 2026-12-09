package com.example.ticketing.fakepg;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FakePgHttpTest {
    private static ConfigurableApplicationContext context;
    private static String origin;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @BeforeAll
    static void start() {
        context = SpringApplication.run(FakePgApplication.class, "--server.port=0");
        origin = "http://127.0.0.1:" + context.getEnvironment().getRequiredProperty("local.server.port");
    }

    @AfterAll
    static void stop() {
        context.close();
    }

    @Test
    @DisplayName("같은 구매자와 인증 키의 재전송은 원거래를 그대로 돌려준다")
    void authenticatesAndReplaysByBuyer() throws Exception {
        String key = newKey();
        JsonNode first = verify(auth("buyer-1", key, "order-1", 20_000), 201);
        assertEquals(first, verify(auth("buyer-1", key, "order-1", 20_000), 200));
        assertEquals(first, verify(get(transaction(first)), 200));
        assertEquals("IDEMPOTENCY_CONFLICT",
                verify(auth("buyer-1", key, "order-1", 30_000), 409).get("code").asText());
        JsonNode other = verify(auth("buyer-2", key, "order-1", 20_000), 201);
        assertNotEquals(first.get("pgPaymentKey"), other.get("pgPaymentKey"));
    }

    @Test
    @DisplayName("인증에는 구매자 식별자와 유효한 요청 값이 필요하다")
    void validatesAuthentication() throws Exception {
        assertTrue(verify(auth(null, newKey(), "order", 20_000), 403).has("message"));
        assertTrue(verify(auth("buyer", newKey(), "order", 0), 400).has("message"));
        assertTrue(verify(auth("buyer", newKey(), " ", 20_000), 400).has("message"));
        assertInvalid(authBody("buyer", newKey(), """
                {"orderId":"order"}
                """));
        assertInvalid(authBody("buyer", newKey(), """
                {"orderId":"order","amountInWon":20000.5}
                """));
        assertInvalid(authBody("buyer", newKey(), """
                {"orderId":"order","amountInWon":9223372036854775808}
                """));
    }

    @Test
    @DisplayName("승인 결과는 재전송과 조회에서 유지되고 키를 다른 원거래에 쓸 수 없다")
    void approvesAndProtectsApprovalKey() throws Exception {
        JsonNode first = authenticate("order-2");
        JsonNode other = authenticate("other-order");
        String approvalKey = newKey();
        String path = transaction(first) + "/approvals/" + approvalKey;
        // Simulate a caller that loses the decision body after the provider commits it.
        HTTP.send(put(path, order("order-2", 20_000)), HttpResponse.BodyHandlers.discarding());
        JsonNode approved = verify(get(path), 200);
        assertEquals("APPROVED", approved.get("status").asText());
        assertTrue(approved.get("decidedAt").asText().endsWith("Z"));
        assertEquals(approved, verify(put(path, order("order-2", 20_000)), 200));
        assertTrue(verify(put(path, order("order-2", 20_001)), 409).has("code"));
        assertTrue(verify(put(transaction(other) + "/approvals/" + approvalKey,
                order("other-order", 20_000)), 409).has("code"));
        assertTrue(verify(get(transaction(other) + "/approvals/" + approvalKey), 404).has("code"));
    }

    @Test
    @DisplayName("원거래가 없거나 승인 기록이 없으면 404이며 승인 입력 불일치는 409다")
    void rejectsMissingOrMismatchedApproval() throws Exception {
        String absent = "/internal/v1/transactions/missing";
        assertTrue(verify(get(absent), 404).has("code"));
        assertTrue(verify(put(absent + "/approvals/" + newKey(), order("order", 20_000)), 404).has("code"));
        JsonNode payment = authenticate("order-3");
        String path = transaction(payment) + "/approvals/" + newKey();
        assertInvalid(put(path, """
                {"amountInWon":20000}
                """));
        assertTrue(verify(put(path, order("wrong-order", 20_000)), 409).has("code"));
        assertTrue(verify(get(path), 404).has("code"));
    }

    @Test
    @DisplayName("같은 환불은 재생되며 일부 금액, 다른 거래의 키, 두 번째 전액 환불은 충돌한다")
    void refundsOriginalAmountOnce() throws Exception {
        JsonNode payment = authenticate("order-4");
        String transaction = transaction(payment);
        String approvalKey = newKey();
        verify(put(transaction + "/approvals/" + approvalKey, order("order-4", 20_000)), 200);
        String refundId = newKey();
        String path = transaction + "/refunds/" + refundId;
        assertInvalid(put(path, refund("order-4", " ", 20_000)));
        assertTrue(verify(put(path, refund("order-4", approvalKey, 10_000)), 409).has("code"));
        assertTrue(verify(get(path), 404).has("code"));
        String body = refund("order-4", approvalKey, 20_000);
        JsonNode refunded = verify(put(path, body), 200);
        assertEquals("APPROVED", refunded.get("status").asText());
        assertEquals(refunded, verify(put(path, body), 200));
        assertEquals(refunded, verify(get(path), 200));
        assertTrue(verify(put(transaction + "/refunds/" + newKey(), body), 409).has("code"));

        JsonNode other = authenticate("order-5");
        String otherTransaction = transaction(other);
        String otherApproval = newKey();
        verify(put(otherTransaction + "/approvals/" + otherApproval, order("order-5", 20_000)), 200);
        assertTrue(verify(put(otherTransaction + "/refunds/" + newKey(),
                refund("order-5", approvalKey, 20_000)), 409).has("code"));
        assertTrue(verify(put(otherTransaction + "/refunds/" + refundId,
                refund("order-5", otherApproval, 20_000)), 409).has("code"));
    }

    @Test
    @DisplayName("전액 환불 두 건이 경합하면 하나만 확정되고 기존 결과를 조회할 수 있다")
    void serializesConcurrentRefunds() throws Exception {
        String transaction = transaction(authenticate("order-race"));
        String approvalKey = newKey();
        verify(put(transaction + "/approvals/" + approvalKey, order("order-race", 20_000)), 200);
        String firstPath = transaction + "/refunds/" + newKey();
        String secondPath = transaction + "/refunds/" + newKey();
        String body = refund("order-race", approvalKey, 20_000);
        CompletableFuture<HttpResponse<String>> first = HTTP.sendAsync(
                put(firstPath, body), HttpResponse.BodyHandlers.ofString());
        CompletableFuture<HttpResponse<String>> second = HTTP.sendAsync(
                put(secondPath, body), HttpResponse.BodyHandlers.ofString());

        int firstStatus = first.join().statusCode();
        int secondStatus = second.join().statusCode();
        assertTrue(firstStatus == 200 && secondStatus == 409 || firstStatus == 409 && secondStatus == 200);
        verify(get(firstPath), firstStatus == 200 ? 200 : 404);
        verify(get(secondPath), secondStatus == 200 ? 200 : 404);
    }

    private static JsonNode authenticate(String orderId) throws Exception {
        return verify(auth("buyer", newKey(), orderId, 20_000), 201);
    }

    private static HttpRequest auth(String buyer, String key, String orderId, long amount) {
        return authBody(buyer, key, order(orderId, amount));
    }

    private static HttpRequest authBody(String buyer, String key, String body) {
        HttpRequest.Builder request = request("/mock/v1/authentications")
                .header("Idempotency-Key", key)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (buyer != null) {
            request.header("X-Buyer-Id", buyer);
        }
        return request.build();
    }

    private static String transaction(JsonNode authentication) {
        return "/internal/v1/transactions/" + authentication.get("pgPaymentKey").asText();
    }

    private static String order(String orderId, long amount) {
        return """
                {"orderId":"%s","amountInWon":%d}
                """.formatted(orderId, amount);
    }

    private static String refund(String orderId, String approvalKey, long amount) {
        return """
                {"orderId":"%s","approvalKey":"%s","amountInWon":%d}
                """.formatted(orderId, approvalKey, amount);
    }

    private static String newKey() {
        return UUID.randomUUID().toString();
    }

    private static HttpRequest get(String path) {
        return request(path).GET().build();
    }

    private static HttpRequest put(String path, String body) {
        return request(path).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private static HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(origin + path));
    }

    private static JsonNode verify(HttpRequest request, int status) throws Exception {
        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(status, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }

    private static void assertInvalid(HttpRequest request) throws Exception {
        assertEquals("INVALID_REQUEST", verify(request, 400).get("code").asText());
    }
}
