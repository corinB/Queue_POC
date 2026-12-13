package com.example.ticketing.availability.schedule.infrastructure;

import com.example.ticketing.availability.TicketAvailabilityApplication;
import com.example.ticketing.availability.schedule.application.BookingReadinessPublication;
import com.example.ticketing.availability.schedule.application.ScreeningOpening;
import com.example.ticketing.availability.schedule.application.ScreeningRegistration;
import com.example.ticketing.availability.schedule.application.ScreeningRegistrationStore;
import com.example.ticketing.availability.schedule.application.ScreeningRuntime;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "TICKETING_ADMISSION_TEST_DB_URL", matches = "jdbc:postgresql:.+")
@EnabledIfEnvironmentVariable(named = "TICKETING_STAGE2_REDIS_PORT", matches = "[0-9]+")
class BookingReadinessPublicationTest {
    private static ConfigurableApplicationContext app;
    private final List<String> screenings = new ArrayList<>();

    @BeforeAll
    static void startApplication() {
        app = new SpringApplicationBuilder(TicketAvailabilityApplication.class)
                .web(WebApplicationType.NONE)
                .run("--ticketing.admission.mode=split", "--spring.kafka.listener.auto-startup=false",
                        "--ticketing.admission.readiness-publication-delay-ms=3600000",
                        "--spring.datasource.url=" + System.getenv("TICKETING_ADMISSION_TEST_DB_URL"),
                        "--spring.data.redis.port=" + System.getenv("TICKETING_STAGE2_REDIS_PORT"));
    }

    @AfterEach
    void removeFixtures() {
        for (String id : screenings) {
            redis().delete(List.of(proofKey(id), stockKey(id)));
            jdbc().sql("DELETE FROM screening_inbox WHERE screening_id = ?").param(id).update();
            jdbc().sql("DELETE FROM screening_stock WHERE screening_id = ?").param(id).update();
            jdbc().sql("DELETE FROM screening WHERE screening_id = ?").param(id).update();
        }
    }

    @AfterAll
    static void stopApplication() {
        if (app != null) {
            app.close();
        }
    }

    @Test
    @DisplayName("회차 개설이 커밋되면 Redis에 가입 근거를 발행하고, 일정 재전달은 재고를 초기화하지 않는다")
    void committedOpeningPublishesReadinessAndReplayRepairsMissingProof() {
        var schedule = schedule();
        String id = schedule.screeningId();
        var opening = app.getBean(ScreeningOpening.class);
        var transaction = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));

        transaction.executeWithoutResult(status -> {
            opening.accept(schedule);
            assertNull(proof(id));
        });

        assertTrue(opened(id));
        assertEquals("7", proof(id));
        assertTrue(published(id));

        redis().opsForHash().put(stockKey(id), "available", "5");
        redis().opsForHash().put(stockKey(id), "held", "2");
        redis().delete(proofKey(id));
        opening.accept(schedule);

        assertEquals("7", proof(id));
        assertEquals("5", redis().opsForHash().get(stockKey(id), "available"));
        assertEquals("2", redis().opsForHash().get(stockKey(id), "held"));
    }

    @Test
    @DisplayName("Redis 재고를 초기화했더라도 개설 커밋 전이나 롤백 뒤에는 가입 근거를 발행하지 않는다")
    void uncommittedOpeningCannotPublishReadiness() {
        var schedule = schedule();
        String id = schedule.screeningId();
        var transaction = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));

        transaction.executeWithoutResult(status -> {
            app.getBean(ScreeningOpening.class).accept(schedule);

            assertTrue(opened(id));
            assertEquals("7", redis().opsForHash().get(stockKey(id), "total"));
            assertNull(proof(id));
            status.setRollbackOnly();
        });

        assertFalse(opened(id));
        assertNull(proof(id));
    }

    @Test
    @DisplayName("개설 커밋 뒤 발행 전에 중단됐어도 복구 작업이 기존 회차의 가입 근거를 채운다")
    void committedOpeningsWithoutPublicationAreRecovered() {
        var schedule = schedule();
        String id = schedule.screeningId();
        var store = app.getBean(ScreeningRegistrationStore.class);
        var runtime = app.getBean(ScreeningRuntime.class);
        var registration = store.record(schedule, 10, 100);
        store.complete(schedule.eventId(), id,
                () -> runtime.initialize(registration.screening(), registration.capacity(), registration.waitingLimit()));
        redis().delete(stockKey(id));

        assertTrue(opened(id));
        assertFalse(published(id));
        assertNull(proof(id));

        app.getBean(BookingReadinessPublication.class).publishPending();

        assertEquals("7", proof(id));
        assertTrue(published(id));
        assertFalse(redis().hasKey(stockKey(id)));
    }

    private ScreeningRegistration schedule() {
        String id = UUID.randomUUID().toString();
        screenings.add(id);
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        return new ScreeningRegistration(UUID.randomUUID().toString(), id, now.minusSeconds(60),
                now.plusSeconds(3600), now.plusSeconds(7200), 7, now);
    }

    private static boolean opened(String id) {
        return jdbc().sql("SELECT opened FROM screening WHERE screening_id = ?")
                .param(id).query(Boolean.class).optional().orElse(false);
    }

    private static boolean published(String id) {
        return jdbc().sql("SELECT booking_readiness_published FROM screening WHERE screening_id = ?")
                .param(id).query(Boolean.class).single();
    }

    private static String proof(String id) {
        return redis().opsForValue().get(proofKey(id));
    }

    private static String proofKey(String id) {
        return "ticket:screening:" + id + ":booking-ready";
    }

    private static String stockKey(String id) {
        return "ticket:screening:" + id + ":stock";
    }

    private static JdbcClient jdbc() {
        return app.getBean(JdbcClient.class);
    }

    private static StringRedisTemplate redis() {
        return app.getBean(StringRedisTemplate.class);
    }
}
