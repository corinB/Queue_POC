package com.example.ticketing.availability.reservation.infrastructure;

import com.example.ticketing.availability.reservation.application.PurchaseFailure;
import com.example.ticketing.availability.reservation.application.PurchasePayments.ApprovalInput;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PaymentsHttpClientTest {
    @Test
    @DisplayName("원거래 조회의 일시 장애는 한 번 재시도하고 승인 요청은 재전송하지 않는다")
    void retriesOnlyTransientLookups() throws IOException {
        var reads = new AtomicInteger();
        var writes = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/internal/v1/payments/order/approval-attempts/attempt", exchange -> {
                try (exchange) {
                    if ("PUT".equals(exchange.getRequestMethod())) {
                        writes.incrementAndGet();
                        exchange.sendResponseHeaders(503, -1);
                    } else if (reads.incrementAndGet() == 1) {
                        exchange.sendResponseHeaders(503, -1);
                    } else {
                        byte[] response = """
                                {"orderId":"order","attemptId":"attempt","pgPaymentKey":"pg",
                                 "amountInWon":20000,"status":"APPROVED","firstSentAt":"2026-12-09T09:00:00Z"}
                                """.getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.sendResponseHeaders(200, response.length);
                        exchange.getResponseBody().write(response);
                    }
                }
            });
            server.start();
            var client = new PaymentsHttpClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    JsonMapper.builder().build());

            var input = new ApprovalInput("pg", 20_000, Instant.parse("2026-12-09T09:05:00Z"), false);
            assertThrows(PurchaseFailure.class, () -> client.submitApproval("order", "attempt", input));
            assertEquals(1, writes.get());
            assertEquals("APPROVED", client.approval("order", "attempt").orElseThrow().status());
            assertEquals(2, reads.get());
        } finally {
            server.stop(0);
        }
    }
}
