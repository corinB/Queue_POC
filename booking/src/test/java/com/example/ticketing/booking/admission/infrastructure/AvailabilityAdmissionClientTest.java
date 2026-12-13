package com.example.ticketing.booking.admission.infrastructure;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import com.example.ticketing.booking.admission.application.AdmissionPreparationGateway.Observation;
import com.example.ticketing.booking.admission.application.AdmissionPreparationGateway.Preparation;
import com.example.ticketing.booking.admission.application.AdmissionStore.Work;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.web.reactive.function.client.WebClient;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AvailabilityAdmissionClientTest {
    private static final String PREPARATION = "/internal/v1/admission-preparations/entry";
    private static final String ABANDONMENT = "/api/v1/reservations/reservation/abandonment";
    private static final Duration AWAIT = Duration.ofSeconds(5);
    private static final Instant ADMITTED_AT = Instant.parse("2026-12-10T00:00:00Z");
    private static final Instant PURCHASE_DEADLINE = ADMITTED_AT.plusSeconds(60);
    private static final String ADMITTED = """
            {"entryId":"entry","screeningId":"screening","buyerId":"buyer +&","status":"ADMITTED",
             "reservationId":"reservation","admittedAt":"2026-12-10T00:00:00Z",
             "purchaseDeadline":"2026-12-10T00:01:00Z","observedAt":"2026-12-10T00:00:01Z"}
            """;
    private static final Work WORK = new Work("entry", "screening", "buyer +&", "PREPARING",
            ADMITTED_AT, "reservation", true);
    private static final ObjectMapper JSON = new ObjectMapper();

    private HttpServer server;
    private ExecutorService executor;
    private AvailabilityAdmissionClient client;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        server.start();
        client = new AvailabilityAdmissionClient(WebClient.builder(), "http://127.0.0.1:" + server.getAddress().getPort(),
                Duration.ofMillis(250), Duration.ofMillis(500));
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
        executor.shutdownNow();
    }

    @Test
    @DisplayName("준비 요청을 받은 뒤 연결을 끊어도 같은 요청을 자동으로 다시 보내지 않는다")
    void doesNotResendPreparationWhenResponseIsLost() {
        var requests = new AtomicInteger();
        handle(PREPARATION, exchange -> {
            exchange.getRequestBody().readAllBytes();
            requests.incrementAndGet();
        });

        assertEquals(new Observation(0, null), client.prepare(WORK).block(AWAIT));
        assertEquals(1, requests.get());
    }

    @Test
    @DisplayName("예매 준비 조회는 리다이렉트를 따라가고 변경 요청은 기존 응답 상태를 반환한다")
    void followsRedirectsForReadsOnly() {
        var redirectedReads = new AtomicInteger();
        var redirectedWrites = new AtomicInteger();
        handle(PREPARATION, exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Location", "/redirected-read");
                respond(exchange, 302, "");
                return;
            }
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Location", "/redirected-write");
            respond(exchange, 307, "");
        });
        handle("/redirected-read", exchange -> {
            redirectedReads.incrementAndGet();
            respond(exchange, 200, ADMITTED);
        });
        handle("/redirected-write", exchange -> {
            redirectedWrites.incrementAndGet();
            respond(exchange, 200, ADMITTED);
        });

        assertEquals("ADMITTED", client.lookup(WORK).block(AWAIT).preparation().status());
        assertEquals(new Observation(307, null), client.prepare(WORK).block(AWAIT));
        assertEquals(1, redirectedReads.get());
        assertEquals(0, redirectedWrites.get());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"302 |", "302 | https://127.0.0.1:1/", "308 | /redirected-read"})
    @DisplayName("예매 준비 조회는 이동할 수 없는 리다이렉트의 응답 상태를 보존한다")
    void preservesUnfollowedReadRedirects(int status, String location) {
        handle(PREPARATION, exchange -> {
            if (location != null) {
                exchange.getResponseHeaders().set("Location", location);
            }
            respond(exchange, status, "");
        });

        assertEquals(new Observation(status, null), client.lookup(WORK).block(AWAIT));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "404 | { | 404", "409 | { | 409", "503 | { | 503", "200 | { | 0", "200 | '' | 0",
            "200 | {\"entryId\":\"other\",\"screeningId\":\"screening\",\"buyerId\":\"buyer +&\"} | 0",
            "200 | {\"entryId\":\"entry\",\"screeningId\":\"other\",\"buyerId\":\"buyer +&\"} | 0",
            "200 | {\"entryId\":\"entry\",\"screeningId\":\"screening\",\"buyerId\":\"other\"} | 0"
    })
    @DisplayName("예매 준비 조회는 업무 응답 상태를 보존하고 식별자가 맞는 200 응답만 신뢰한다")
    void preservesStatusAndChecksResponseIdentity(int status, String body, int expectedStatus) {
        handle(PREPARATION, exchange -> respond(exchange, status, body));

        assertEquals(new Observation(expectedStatus, null), client.lookup(WORK).block(AWAIT));
    }

    @Test
    @DisplayName("예매 준비·확정·종료와 예약 철회는 기존 경로·요청 본문·헤더를 사용한다")
    void preservesInternalRequestContract() {
        var requests = new ConcurrentLinkedQueue<RecordedRequest>();
        handle(PREPARATION, exchange -> {
            requests.add(record(exchange));
            respond(exchange, 200, ADMITTED);
        });
        handle(ABANDONMENT, exchange -> {
            requests.add(record(exchange));
            respond(exchange, 202, "{");
        });

        var admitted = new Observation(200, new Preparation("entry", "screening", "buyer +&", "ADMITTED",
                "reservation", ADMITTED_AT, PURCHASE_DEADLINE));
        assertEquals(admitted, client.prepare(WORK).block(AWAIT));
        assertEquals(admitted, client.confirm(WORK).block(AWAIT));
        assertEquals(admitted, client.close(WORK).block(AWAIT));
        assertEquals(202, client.abandon(WORK).block(AWAIT));

        var sent = List.copyOf(requests);
        assertEquals(4, sent.size());
        assertJsonRequest(sent.get(0), PREPARATION, """
                {"screeningId":"screening","buyerId":"buyer +&"}
                """);
        assertJsonRequest(sent.get(1), PREPARATION + "/confirmation", """
                {"screeningId":"screening","buyerId":"buyer +&","admittedAt":"2026-12-10T00:00:00Z"}
                """);
        assertEquals(new RecordedRequest("DELETE", PREPARATION, "screeningId=screening&buyerId=buyer%20%2B%26",
                "application/x-www-form-urlencoded", null, null, ""), sent.get(2));
        assertEquals(new RecordedRequest("POST", ABANDONMENT, null, "application/x-www-form-urlencoded",
                "buyer +&", "queue-withdrawal-entry", ""), sent.get(3));
    }

    private void handle(String path, HttpHandler handler) {
        server.createContext(path, exchange -> {
            try (exchange) {
                handler.handle(exchange);
            }
        });
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static RecordedRequest record(HttpExchange exchange) throws IOException {
        var uri = exchange.getRequestURI();
        var headers = exchange.getRequestHeaders();
        return new RecordedRequest(exchange.getRequestMethod(), uri.getRawPath(), uri.getRawQuery(),
                headers.getFirst("Content-Type"), headers.getFirst("X-Buyer-Id"), headers.getFirst("Idempotency-Key"),
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
    }

    private static void assertJsonRequest(RecordedRequest request, String path, String body) {
        assertEquals("PUT", request.method());
        assertEquals(path, request.path());
        assertEquals("application/json", request.contentType());
        assertEquals(JSON.readTree(body), JSON.readTree(request.body()));
    }

    private record RecordedRequest(String method, String path, String query, String contentType,
                                   String buyerId, String idempotencyKey, String body) {
    }
}
