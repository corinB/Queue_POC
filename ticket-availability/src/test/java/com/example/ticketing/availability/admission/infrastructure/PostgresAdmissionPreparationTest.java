package com.example.ticketing.availability.admission.infrastructure;

import com.example.ticketing.availability.TicketAvailabilityApplication;
import com.example.ticketing.availability.admission.application.SplitAdmissionPreparations;
import com.example.ticketing.availability.admission.domain.model.AdmissionPreparation;
import com.example.ticketing.availability.admission.domain.model.AdmissionPreparation.Identity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "TICKETING_ADMISSION_TEST_DB_URL", matches = "jdbc:postgresql:.+")
class PostgresAdmissionPreparationTest {
    @Test
    @DisplayName("예매 저장 뒤 준비 상태 갱신이 실패하면 롤백하고 동시 재시도는 같은 예매를 확정한다")
    void rollsBackReservationBeforeConcurrentRetry() throws Exception {
        try (var app = new SpringApplicationBuilder(TicketAvailabilityApplication.class)
                .web(WebApplicationType.NONE)
                .run("--ticketing.admission.mode=split", "--spring.kafka.listener.auto-startup=false",
                        "--spring.datasource.url=" + System.getenv("TICKETING_ADMISSION_TEST_DB_URL"))) {
            var admissions = app.getBean(SplitAdmissionPreparations.class);
            var jdbc = app.getBean(JdbcClient.class);
            String screeningId = UUID.randomUUID().toString();
            var identity = new Identity(UUID.randomUUID().toString(), screeningId, "buyer");
            Instant admittedAt = Instant.now();
            jdbc.sql("""
                    INSERT INTO screening (screening_id, opens_at, closes_at, starts_at, total_quantity,
                        registered_at, checkout_capacity, waiting_limit)
                    VALUES (?, now() - interval '1 hour', now() + interval '1 hour',
                        now() + interval '2 hours', 3, now(), 1, 10)
                    """).param(screeningId).update();
            try {
                admissions.prepare(identity);
                installFailure(jdbc, identity.entryId());
                try {
                    var failure = assertThrows(DataAccessException.class, () -> admissions.confirm(identity, admittedAt));
                    assertTrue(failure.getMostSpecificCause().getMessage().contains("forced confirmation failure"));
                    assertEquals(AdmissionPreparation.Status.PREPARED,
                            admissions.get(identity.entryId()).preparation().status());
                    assertEquals(0, reservationCount(jdbc, identity.entryId()));
                } finally {
                    jdbc.sql("DROP TRIGGER test_admission_confirmation_failure ON admission_preparation").update();
                    jdbc.sql("DROP FUNCTION test_fail_admission_confirmation()").update();
                }

                try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
                    var start = new CountDownLatch(1);
                    Callable<AdmissionPreparation.Confirmation> confirm = () -> {
                        start.await();
                        return admissions.confirm(identity, admittedAt).preparation().confirmation().orElseThrow();
                    };
                    var first = threads.submit(confirm);
                    var second = threads.submit(confirm);
                    start.countDown();
                    assertEquals(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
                }
                assertEquals(1, reservationCount(jdbc, identity.entryId()));
                assertEquals(admittedAt.plusSeconds(300), admissions.get(identity.entryId()).purchaseDeadline());
            } finally {
                jdbc.sql("DELETE FROM admission_preparation WHERE entry_id = ?").param(identity.entryId()).update();
                jdbc.sql("DELETE FROM reservation_state WHERE entry_id = ?").param(identity.entryId()).update();
                jdbc.sql("DELETE FROM screening WHERE screening_id = ?").param(screeningId).update();
            }
        }
    }

    private static int reservationCount(JdbcClient jdbc, String entryId) {
        return jdbc.sql("SELECT count(*) FROM reservation_state WHERE entry_id = ?")
                .param(entryId).query(Integer.class).single();
    }

    private static void installFailure(JdbcClient jdbc, String entryId) {
        jdbc.sql("""
                CREATE FUNCTION test_fail_admission_confirmation() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'forced confirmation failure' USING ERRCODE = '23514';
                END;
                $$
                """).update();
        jdbc.sql("""
                CREATE TRIGGER test_admission_confirmation_failure BEFORE UPDATE ON admission_preparation
                FOR EACH ROW WHEN (NEW.entry_id = '%s' AND NEW.status = 'ADMITTED')
                EXECUTE FUNCTION test_fail_admission_confirmation()
                """.formatted(entryId)).update();
    }
}
