package com.example.ticketing.payments.approval.infrastructure;

import com.example.ticketing.payments.approval.application.PgGateway;
import com.example.ticketing.payments.approval.domain.vo.ApprovalTransaction;
import com.example.ticketing.payments.approval.domain.vo.ReconciliationResult;
import com.example.ticketing.payments.approval.domain.vo.RefundTransaction;
import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class PgHttpGatewayTest {
    private static final Instant NOW = Instant.parse("2026-12-09T18:59:59Z");
    private static final ApprovalTransaction APPROVAL = new ApprovalTransaction("order-1", "pg-1", "approval-1", 30_000);
    private static final RefundTransaction REFUND = new RefundTransaction("order-1", "pg-1", "refund-1", 30_000);
    private final ObjectMapper mapper = new ObjectMapper();
    private final CircuitBreaker mutations = CircuitBreaker.ofDefaults("test-mutations");
    private final CircuitBreaker lookups = CircuitBreaker.ofDefaults("test-lookups");
    private HttpServer server;
    private PgGateway gateway;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        gateway = new PgHttpGateway(URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                Clock.fixed(NOW, ZoneOffset.UTC), mapper, Duration.ofSeconds(1), Duration.ofSeconds(2), mutations, lookups);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    @DisplayName("회로가 열린 승인과 기한 정각의 승인은 전송하지 않고 원거래는 별도로 조회한다")
    void blocksMutationsAndAllowsLookup() {
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/internal/v1/transactions/pg-1/approvals/approval-1", exchange -> {
            calls.incrementAndGet();
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });

        assertEquals(PgGateway.Status.NOT_SENT, gateway.sendApproval(APPROVAL, NOW).status());
        mutations.transitionToOpenState();
        assertEquals(PgGateway.Status.NOT_SENT, gateway.sendApproval(APPROVAL, NOW.plusSeconds(1)).status());
        assertEquals(PgGateway.Status.MISSING, gateway.approval(APPROVAL).status());
        lookups.transitionToOpenState();
        assertEquals(PgGateway.Status.NOT_SENT, gateway.approval(APPROVAL).status());
        assertEquals(1, calls.get());
    }

    @Test
    @DisplayName("전송 근거를 기록하는 동안 구매 기한 정각이 되면 PG 본문을 발행하지 않는다")
    void blocksBodyWhenDeadlineArrivesDuringWitness() {
        Instant cutoff = NOW.plusSeconds(1);
        var time = new AtomicReference<>(NOW);
        var writes = new AtomicInteger();
        var witnesses = new AtomicInteger();
        server.createContext("/internal/v1/transactions/pg-1/approvals/approval-1", exchange -> {
            try (exchange) {
                if (exchange.getRequestBody().readAllBytes().length > 0) {
                    writes.incrementAndGet();
                }
                exchange.sendResponseHeaders(404, -1);
            }
        });
        var atBoundary = new PgHttpGateway(URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                mutableClock(time, ZoneOffset.UTC), mapper, Duration.ofSeconds(1), Duration.ofSeconds(2), mutations, lookups);

        var reply = atBoundary.sendApproval(APPROVAL, cutoff, attempted -> {
            witnesses.incrementAndGet();
            time.set(cutoff);
            return true;
        });
        assertEquals(PgGateway.Status.NOT_SENT, reply.status());
        assertNull(reply.bodyPublishedAt());
        assertEquals(1, witnesses.get());
        assertEquals(0, writes.get());
    }

    private static Clock mutableClock(AtomicReference<Instant> time, ZoneId zone) {
        return new Clock() {
            @Override
            public ZoneId getZone() {
                return zone;
            }

            @Override
            public Clock withZone(ZoneId otherZone) {
                return mutableClock(time, otherZone);
            }

            @Override
            public Instant instant() {
                return time.get();
            }
        };
    }

    @Test
    @DisplayName("전액 환불은 원승인과 원금을 전송하고 일치하는 원환불의 확정 결과만 반환한다")
    void verifiesRefundRequestAndResponse() throws Exception {
        AtomicReference<String> request = new AtomicReference<>();
        AtomicReference<String> order = new AtomicReference<>("order-1");
        server.createContext("/internal/v1/transactions/pg-1/refunds/refund-1", exchange -> {
            request.set(exchange.getRequestMethod() + " " + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String body = """
                    {"pgPaymentKey":"pg-1","refundId":"refund-1","orderId":"%s","approvalKey":"approval-1",
                    "amountInWon":30000,"status":"APPROVED","decidedAt":"2026-12-09T18:59:59Z"}
                    """.formatted(order.get());
            byte[] json = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, json.length);
            exchange.getResponseBody().write(json);
            exchange.close();
        });

        PgGateway.Reply<PgGateway.Decision> result = gateway.sendRefund(REFUND, "approval-1");
        assertEquals(PgGateway.Status.OK, result.status());
        assertEquals(ReconciliationResult.APPROVED, result.value().result());
        assertEquals(NOW, result.bodyPublishedAt());
        assertEquals("PUT " + mapper.readTree("{\"orderId\":\"order-1\",\"approvalKey\":\"approval-1\",\"amountInWon\":30000}"),
                request.get());

        order.set("other-order");
        assertEquals(PgGateway.Status.INVALID_RESPONSE, gateway.refund(REFUND, "approval-1").status());
    }
}
