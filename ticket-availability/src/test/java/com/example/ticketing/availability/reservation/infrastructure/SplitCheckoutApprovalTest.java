package com.example.ticketing.availability.reservation.infrastructure;

import com.example.ticketing.availability.TicketAvailabilityApplication;
import com.example.ticketing.availability.admission.application.SplitAdmissionPreparations;
import com.example.ticketing.availability.admission.domain.model.AdmissionPreparation.Identity;
import com.example.ticketing.availability.schedule.application.ScreeningOpening;
import com.example.ticketing.availability.schedule.application.ScreeningRegistration;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "TICKETING_CHECKOUT_TEST_DB_URL", matches = "jdbc:postgresql:.+")
@EnabledIfEnvironmentVariable(named = "TICKETING_CHECKOUT_TEST_REDIS_PORT", matches = "[0-9]+")
class SplitCheckoutApprovalTest {
    private final HttpClient client = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "같은 응답에서 승인과 발급 완료, 200, false, false",
            "승인 진행 중이면 같은 시도 조회, 202, false, false",
            "승인 서비스 일시 장애 뒤 같은 시도 조회, 503, false, false",
            "조회 미발견 뒤 같은 시도 재접수, 503, true, false",
            "기한 전 전송한 승인을 기한 뒤 확인해도 두 장을 한 번 판매하고 발급, 202, false, true"
    })
    @DisplayName("승인 PUT 결과 또는 같은 시도의 복구 결과로 판매와 발급을 마친다")
    void issuesTicketsWithSameApprovalAttempt(String scenario, int firstStatus, boolean missingOnLookup,
                                             boolean observedAfterDeadline) throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var attempts = new CopyOnWriteArrayList<String>();
        var submissions = new AtomicInteger();
        var testOrder = new AtomicReference<String>();
        var firstSentAt = new AtomicReference<Instant>();
        var clock = new MutableClock(Instant.now().truncatedTo(ChronoUnit.MILLIS));
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            upstream.createContext("/internal/v1/payments/", exchange -> {
                try (exchange) {
                    String method = exchange.getRequestMethod();
                    var path = exchange.getRequestURI().getPath().split("/");
                    if (!path[4].equals(testOrder.get())) {
                        exchange.sendResponseHeaders(409, -1);
                        return;
                    }
                    calls.add(method);
                    attempts.add(path[6]);
                    if ("PUT".equals(method) && submissions.incrementAndGet() == 1) {
                        firstSentAt.set(clock.instant());
                        if (firstStatus != 200) {
                            exchange.getResponseHeaders().set("Location", exchange.getRequestURI().getPath());
                            exchange.sendResponseHeaders(firstStatus, -1);
                            return;
                        }
                    }
                    if ("GET".equals(method) && (missingOnLookup || submissions.get() == 0)) {
                        exchange.sendResponseHeaders(404, -1);
                        return;
                    }
                    byte[] response = """
                            {"orderId":"%s","attemptId":"%s","pgPaymentKey":"pg","approvalKey":"approval",
                             "amountInWon":20000,"status":"APPROVED",
                             "firstSentAt":"%s","confirmedAt":"%s","observedAt":"%s"}
                            """.formatted(path[4], path[6], firstSentAt.get(), clock.instant(), clock.instant())
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, response.length);
                    exchange.getResponseBody().write(response);
                }
            });
            upstream.start();

            try (var app = new SpringApplicationBuilder(TicketAvailabilityApplication.class)
                    .initializers(context -> ((GenericApplicationContext) context).registerBean(
                            "checkoutTestClock", Clock.class, () -> clock, bean -> bean.setPrimary(true)))
                    .run(
                    "--server.port=0", "--ticketing.admission.mode=split",
                    "--spring.kafka.listener.auto-startup=false", "--ticketing.recovery.delay-ms=600000",
                    "--spring.datasource.url=" + System.getenv("TICKETING_CHECKOUT_TEST_DB_URL"),
                    "--spring.data.redis.port=" + System.getenv("TICKETING_CHECKOUT_TEST_REDIS_PORT"),
                    "--ticketing.payments.base-url=http://127.0.0.1:" + upstream.getAddress().getPort())) {
                var now = clock.instant();
                String screening = UUID.randomUUID().toString();
                app.getBean(ScreeningOpening.class).accept(new ScreeningRegistration(UUID.randomUUID().toString(),
                        screening, now.minusSeconds(60), now.plusSeconds(600), now.plusSeconds(900), 10, now));
                var identity = new Identity(UUID.randomUUID().toString(), screening, "buyer");
                var preparation = app.getBean(SplitAdmissionPreparations.class);
                preparation.prepare(identity);
                var admitted = preparation.confirm(identity, now);
                String reservation = admitted.preparation().confirmation().orElseThrow().reservationId();
                String port = app.getEnvironment().getRequiredProperty("local.server.port");
                String route = "http://127.0.0.1:" + port + "/api/v1/reservations/" + reservation;

                assertEquals(200, request(route + "/selection", "PUT", "selection",
                        "{\"expectedSelectionVersion\":0,\"quantity\":2}").statusCode());
                var hold = request(route + "/holds", "POST", "hold", "{\"selectionVersion\":1}");
                assertEquals(201, hold.statusCode());
                testOrder.set(json.readTree(hold.body()).path("orderId").asString());
                var payment = request(route + "/payment-attempts", "POST", "checkout", "{\"pgPaymentKey\":\"pg\"}");

                assertEquals(List.of("PUT"), calls);
                if (firstStatus != 200) {
                    assertEquals(202, payment.statusCode(), payment.body());
                    var pending = json.readTree(payment.body());
                    assertEquals("/api/v1/reservations/" + reservation + "/payment-attempts/"
                            + pending.path("attemptId").asString(), payment.headers().firstValue("Location").orElseThrow());
                    assertEquals(0, app.getBean(JdbcClient.class)
                            .sql("SELECT count(*) FROM screening_sale WHERE reservation_id = ?").param(reservation)
                            .query(Integer.class).single());
                    if (observedAfterDeadline) {
                        assertTrue(firstSentAt.get().isBefore(admitted.purchaseDeadline()));
                        clock.advanceTo(admitted.purchaseDeadline().plusSeconds(1));
                    }
                    payment = request(route + "/payment-attempts", "POST", "checkout", "{\"pgPaymentKey\":\"pg\"}");
                    assertEquals(missingOnLookup ? List.of("PUT", "GET", "PUT") : List.of("PUT", "GET"), calls);
                    assertEquals(1, attempts.stream().distinct().count());
                    assertEquals(pending.path("attemptId"), json.readTree(payment.body()).path("attemptId"));
                }
                assertEquals(200, payment.statusCode(), payment.body());
                var result = json.readTree(payment.body());
                assertEquals("ISSUED", result.path("status").asString());
                assertEquals(2, result.path("issuedQuantity").asInt());
                assertTrue(payment.headers().firstValue("Location").isEmpty());
                assertEquals(2, app.getBean(JdbcClient.class)
                        .sql("SELECT quantity FROM screening_sale WHERE reservation_id = ?")
                        .param(reservation).query(Integer.class).single());
                if (observedAfterDeadline) {
                    var replay = request(route + "/payment-attempts", "POST", "checkout", "{\"pgPaymentKey\":\"pg\"}");
                    assertEquals(200, replay.statusCode(), replay.body());
                    var issued = json.readTree(replay.body());
                    assertEquals(result.path("attemptId"), issued.path("attemptId"));
                    assertEquals(2, issued.path("issuedQuantity").asInt());
                    assertEquals(List.of("PUT", "GET"), calls);
                    assertEquals(2, app.getBean(JdbcClient.class)
                            .sql("SELECT quantity FROM screening_sale WHERE reservation_id = ?")
                            .param(reservation).query(Integer.class).single());
                }
            }
        } finally {
            upstream.stop(0);
        }
    }

    private HttpResponse<String> request(String uri, String method, String key, String body) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(uri))
                        .header("X-Buyer-Id", "buyer").header("Idempotency-Key", key)
                        .header("Content-Type", "application/json")
                        .method(method, HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> time;

        private MutableClock(Instant initial) {
            time = new AtomicReference<>(initial);
        }

        void advanceTo(Instant instant) {
            time.set(instant);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(instant(), zone);
        }

        @Override
        public Instant instant() {
            return time.get();
        }
    }
}
