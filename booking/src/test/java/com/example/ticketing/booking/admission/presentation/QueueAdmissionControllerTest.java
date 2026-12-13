package com.example.ticketing.booking.admission.presentation;

import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;

import com.example.ticketing.booking.admission.application.AdmissionStore;
import com.example.ticketing.booking.admission.application.QueueAdmission;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.ResponseEntity;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class QueueAdmissionControllerTest {
    private static final String ENTRY_ID = "waiting-entry";
    private static final Instant NOW = Instant.parse("2026-12-10T00:00:00Z");
    private static final ObjectMapper JSON = new ObjectMapper();

    @ParameterizedTest
    @CsvSource(nullValues = "null", value = {"1, 1600", "10, 1600", "11, 2600", "100, 2600",
            "101, 5800", "300, 5800", "301, 7800", "1000, 7800", "1001, 9800",
            "0, 5000", "-1, 5000", "null, 5000"})
    @DisplayName("대기 폴링은 순번 구간과 대기 ID에 맞는 권장 간격을 반환한다")
    void waitingPollHint(Long position, int expectedMillis) {
        try (var context = context(true, new AdmissionStore.Result("OK", waiting(position), null, false))) {
            var response = poll(controller(context));
            assertEquals(200, response.getStatusCode().value());
            var body = json(response.getBody());
            assertEquals(expectedMillis, body.path("nextPollAfterMs").asInt());
            var fields = (ObjectNode) body;
            fields.remove("nextPollAfterMs");
            assertEquals(json(waiting(position)), fields);
        }
    }

    @Test
    @DisplayName("다른 Booking 인스턴스에서 같은 폴링 결과를 재생해도 권장 간격이 같다")
    void replayAcrossInstances() {
        var snapshot = new AdmissionStore.Result("OK", waiting(101L), null, false);
        try (var first = context(true, snapshot); var second = context(true, snapshot)) {
            var initial = json(poll(controller(first)).getBody()).path("nextPollAfterMs");
            var replayed = json(poll(controller(second)).getBody()).path("nextPollAfterMs");
            assertEquals(5800, initial.asInt());
            assertEquals(initial, replayed);
        }
    }

    @Test
    @DisplayName("같은 순번 구간에서도 대기 ID에 따라 권장 간격을 분산한다")
    void distributesHintsWithinTheSamePositionBand() {
        var otherEntry = new AdmissionStore.Entry("second-entry", "screening", 3L, NOW, "WAITING",
                101L, NOW, NOW.plusSeconds(30), null, null, null, null);
        try (var context = context(true, new AdmissionStore.Result("OK", otherEntry, null, false))) {
            var response = controller(context).poll("second-entry", "buyer", "token", "key",
                    new QueueAdmissionController.PollInput(NOW)).block();
            assertEquals(4200, json(response.getBody()).path("nextPollAfterMs").asInt());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"CREATED", "OK"})
    @DisplayName("대기 신청과 재조회는 대기 응답에 5초를 안내한다")
    void joinHint(String code) {
        try (var context = context(true, new AdmissionStore.Result(code, waiting(1001L), "token", false))) {
            var response = controller(context).join("screening", "buyer", "key").block();
            var created = "CREATED".equals(code);
            assertEquals(created ? 201 : 200, response.getStatusCode().value());
            assertEquals(created ? "/api/v1/queue-entries/" + ENTRY_ID : null,
                    response.getHeaders().getFirst("Location"));
            var body = json(response.getBody());
            assertEquals("token", body.path("queueToken").stringValue());
            assertEquals(5000, body.path("entry").path("nextPollAfterMs").asInt());
        }
    }

    @Test
    @DisplayName("기본 설정과 상태 조회·철회 응답에는 권장 간격을 생략한다")
    void hintIsOmittedOutsideEnabledJoinAndPoll() {
        var snapshot = new AdmissionStore.Result("OK", waiting(101L), "token", false);
        try (var defaults = context(false, snapshot); var enabled = context(true, snapshot)) {
            var off = controller(defaults);
            var on = controller(enabled);
            assertFalse(json(poll(off).getBody()).has("nextPollAfterMs"));
            assertFalse(json(off.join("screening", "buyer", "key").block().getBody()).path("entry").has("nextPollAfterMs"));
            assertFalse(json(on.get(ENTRY_ID, "buyer", "token").block().getBody()).has("nextPollAfterMs"));
            assertFalse(json(on.withdraw(ENTRY_ID, "buyer", "token").block().getBody()).has("nextPollAfterMs"));
        }
    }

    @Test
    @DisplayName("입장 완료 응답과 오류 응답에는 권장 간격을 생략한다")
    void hintIsOmittedForAdmittedAndProblemResponses() {
        var admitted = new AdmissionStore.Entry(ENTRY_ID, "screening", 3L, NOW, "ADMITTED",
                null, null, null, "reservation", NOW, NOW.plusSeconds(60), null);
        try (var enabled = context(true, new AdmissionStore.Result("OK", admitted, "token", false));
             var rejected = context(true, new AdmissionStore.Result("INVALID_TOKEN", null, null, false))) {
            assertEquals(json(admitted), json(poll(controller(enabled)).getBody()));
            assertEquals(json(admitted),
                    json(controller(enabled).join("screening", "buyer", "key").block().getBody()).path("entry"));
            var response = poll(controller(rejected));
            assertEquals(403, response.getStatusCode().value());
            assertEquals("INVALID_TOKEN", json(response.getBody()).path("code").stringValue());
            assertFalse(json(response.getBody()).has("nextPollAfterMs"));
        }
    }

    private static QueueAdmissionController controller(AnnotationConfigApplicationContext context) {
        return context.getBean(QueueAdmissionController.class);
    }

    private static ResponseEntity<?> poll(QueueAdmissionController controller) {
        return controller.poll(ENTRY_ID, "buyer", "token", "key", new QueueAdmissionController.PollInput(NOW)).block();
    }

    private static JsonNode json(Object value) {
        return JSON.readTree(JSON.writeValueAsBytes(value));
    }

    private static AdmissionStore.Entry waiting(Long position) {
        return new AdmissionStore.Entry(ENTRY_ID, "screening", 3L, NOW, "WAITING",
                position, NOW, NOW.plusSeconds(30), null, null, null, null);
    }

    private static AnnotationConfigApplicationContext context(boolean enabled, AdmissionStore.Result snapshot) {
        var context = new AnnotationConfigApplicationContext();
        if (enabled) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test",
                    Map.of("ticketing.admission.adaptive-poll-hint-enabled", "true")));
        }
        var store = (AdmissionStore) Proxy.newProxyInstance(AdmissionStore.class.getClassLoader(),
                new Class<?>[]{AdmissionStore.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "join", "heartbeat", "get", "withdraw" -> Mono.just(snapshot);
                    default -> throw new AssertionError("Unexpected store operation " + method.getName());
                });
        context.registerBean(QueueAdmission.class, () -> new QueueAdmission(store, null,
                Clock.fixed(NOW, ZoneOffset.UTC), Duration.ofSeconds(5)));
        context.register(QueueAdmissionController.class);
        context.refresh();
        return context;
    }
}
