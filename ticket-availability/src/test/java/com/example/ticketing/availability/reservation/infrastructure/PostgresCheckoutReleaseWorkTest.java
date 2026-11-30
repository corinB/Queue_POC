package com.example.ticketing.availability.reservation.infrastructure;

import com.example.ticketing.availability.TicketAvailabilityApplication;
import com.example.ticketing.availability.admission.application.AdmittedEntry;
import com.example.ticketing.availability.admission.application.SplitAdmissionPreparations;
import com.example.ticketing.availability.admission.domain.model.AdmissionPreparation.Identity;
import com.example.ticketing.availability.inventory.application.TicketStockSales;
import com.example.ticketing.availability.inventory.domain.vo.SaleTarget;
import com.example.ticketing.availability.inventory.domain.vo.TicketQuantity;
import com.example.ticketing.availability.reservation.application.CheckoutFlow;
import com.example.ticketing.availability.reservation.application.CheckoutReleaseWork;
import com.example.ticketing.availability.reservation.application.CheckoutReleaseWork.Outcome;
import com.example.ticketing.availability.reservation.application.CheckoutReleaseWorkStore;
import com.example.ticketing.availability.reservation.application.PurchaseRepository;
import com.example.ticketing.availability.reservation.application.PurchaseWork.ApprovalAttempt;
import com.example.ticketing.availability.reservation.domain.model.Reservation;
import com.example.ticketing.availability.reservation.domain.model.Reservation.ApprovalOutcome;
import com.example.ticketing.availability.reservation.domain.model.Reservation.ApprovalTransmission;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "TICKETING_RELEASE_TEST_DB_URL", matches = "jdbc:postgresql:.+")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresCheckoutReleaseWorkTest {
    private ConfigurableApplicationContext app;
    private JdbcClient jdbc;
    private PurchaseRepository purchases;
    private TicketStockSales sales;
    private CheckoutReleaseWorkStore releases;

    @BeforeAll
    void start() {
        app = new SpringApplicationBuilder(TicketAvailabilityApplication.class).web(WebApplicationType.NONE).run(
                "--ticketing.admission.mode=split", "--spring.kafka.listener.auto-startup=false",
                "--ticketing.recovery.delay-ms=600000", "--ticketing.checkout-release.registration-delay-ms=600000",
                "--spring.data.redis.port=" + System.getenv().getOrDefault("TICKETING_RELEASE_TEST_REDIS_PORT", "26408"),
                "--spring.datasource.url=" + System.getenv("TICKETING_RELEASE_TEST_DB_URL"));
        jdbc = app.getBean(JdbcClient.class);
        purchases = app.getBean(PurchaseRepository.class);
        sales = app.getBean(TicketStockSales.class);
        releases = app.getBean(CheckoutReleaseWorkStore.class);
    }

    @AfterAll
    void stop() {
        if (app != null) {
            app.close();
        }
    }

    @Test
    @DisplayName("입장한 구매자가 선점 전에 포기하면 원래 신청의 반환 근거가 한 건 남는다")
    void recordsAbandonmentOnce() {
        var booking = admitted();
        var checkout = app.getBean(CheckoutFlow.class);
        checkout.abandon(booking.reservationId(), booking.buyer());
        checkout.abandon(booking.reservationId(), booking.buyer());

        assertEquals(Reservation.Status.ABANDONED, status(booking));
        assertEquals(1, workCount(booking));
        var work = pending(booking);
        assertEquals(Outcome.ABANDONED, work.outcome());
        assertEquals(booking.buyer(), work.buyerId());
        assertEquals(booking.screening(), work.screeningId());
        assertEquals(booking.reservationId(), work.reservationId());
        assertEquals(reservation(booking).orderId(), work.orderId());
        assertTrue(reservation(booking).checkoutFinishPending());
        assertFalse(purchases.due(booking.now().plusSeconds(3600), "", 100).contains(booking.reservationId()));
    }

    @Test
    @DisplayName("판매 커밋 실패는 판매 영수증·재고·예매 판매 상태·반환 근거를 모두 롤백한다")
    void soldEvidenceRollsBackWithSale() {
        var booking = admitted();
        hold(booking);
        approve(booking, ApprovalOutcome.APPROVED);
        assertEquals(0, workCount(booking));

        failCommitOfWork(booking, () -> sell(booking));
        assertEquals(10, sales.unsold(booking.screening()));
        assertEquals(0, saleCount(booking));
        assertEquals(Reservation.Status.CONFIRMED, status(booking));
        assertTrue(reservation(booking).saleToConfirm().isPresent());
        assertEquals(0, workCount(booking));

        sell(booking);
        assertEquals(8, sales.unsold(booking.screening()));
        assertEquals(1, saleCount(booking));
        assertEquals(0, reservation(booking).issuedQuantity());
        var original = pending(booking);
        assertEquals(Outcome.SOLD, original.outcome());
        assertEquals(1, workCount(booking));

        purchases.update(booking.reservationId(), purchase -> purchase.reservation().issueTickets());
        assertEquals(2, reservation(booking).issuedQuantity());
        assertEquals(original, pending(booking));
        assertEquals(1, saleCount(booking));
        assertEquals(1, workCount(booking));
    }

    @Test
    @DisplayName("미판매 종료의 커밋 실패는 종료 상태와 반환 근거를 함께 롤백한다")
    void unsoldEvidenceRollsBackWithTermination() {
        var booking = admitted();
        Runnable terminate = () -> purchases.update(booking.reservationId(), purchase -> {
            purchase.reservation().expire(booking.now().plusSeconds(301), ApprovalTransmission.NOT_SENT);
            return null;
        });
        failCommitOfWork(booking, terminate);
        assertEquals(Reservation.Status.QUANTITY_UNSELECTED, status(booking));
        assertEquals(0, saleCount(booking));
        assertEquals(0, workCount(booking));
        terminate.run();
        assertEquals(Reservation.Status.EXPIRED, status(booking));
        assertEquals(Outcome.EXPIRED, pending(booking).outcome());
    }

    @Test
    @DisplayName("승인 미확인과 기한 전 미전송은 유지하며 확정 거절 근거는 선점 해제 뒤 등록할 수 있다")
    void declineWaitsForStockRelease() {
        var booking = admitted();
        hold(booking);
        purchases.update(booking.reservationId(), purchase -> {
            purchase.work().attempts().put("pay", new ApprovalAttempt("attempt", "pg", "NOT_SENT", null));
            purchase.work(purchase.work().activeAttempt("pay"));
            return null;
        });
        assertEquals(Reservation.Status.FULLY_HELD, status(booking));
        assertEquals(0, workCount(booking));

        purchases.update(booking.reservationId(), purchase -> {
            purchase.reservation().expire(booking.now().plusSeconds(301), ApprovalTransmission.UNKNOWN);
            return null;
        });
        assertEquals(Reservation.Status.AWAITING_APPROVAL_OUTCOME, status(booking));
        assertEquals(0, workCount(booking));

        approve(booking, ApprovalOutcome.DECLINED);
        assertEquals(1, workCount(booking));
        assertFalse(isPending(booking));
        purchases.update(booking.reservationId(), purchase -> purchase.reservation()
                .confirmHoldReleased(purchase.reservation().holdToRelease().orElseThrow()));
        assertEquals(Outcome.DECLINED, pending(booking).outcome());
    }

    @Test
    @DisplayName("이미 판매한 구매의 환불은 새 정원 반환 근거를 만들지 않는다")
    void refundKeepsOriginalSaleWork() {
        var booking = admitted();
        hold(booking);
        approve(booking, ApprovalOutcome.APPROVED);
        sell(booking);
        var original = pending(booking);
        purchases.update(booking.reservationId(), purchase -> {
            var reservation = purchase.reservation();
            assertTrue(reservation.issueTickets());
            reservation.requestCancellation("cancel", "refund", booking.now()).orElseThrow();
            var refund = new Reservation.RefundRequest("refund", booking.reservationId(), reservation.orderId(),
                    reservation.orderTotal().orElseThrow());
            assertTrue(reservation.confirmRefundRequested(refund));
            assertTrue(reservation.cancelTicketsAfterRefundApproval(refund, 2));
            return null;
        });
        assertEquals(Reservation.Status.CANCELLED, status(booking));
        assertEquals(original, pending(booking));
        assertEquals(1, workCount(booking));
    }

    @Test
    @DisplayName("이미 저장된 분리 종료는 복구하고 같은 상태라도 분리 입장 이력이 없는 예매에는 기록하지 않는다")
    void recoversCommittedSplitTerminationOnly() {
        var booking = admitted();
        jdbc.sql("""
                UPDATE reservation_state SET state = jsonb_set(state::jsonb, '{status}', '"ABANDONED"')::text,
                    actionable = true WHERE reservation_id = ?
                """).param(booking.reservationId()).update();
        assertEquals(0, workCount(booking));
        assertTrue(purchases.due(booking.now(), "", 100).contains(booking.reservationId()));
        purchases.update(booking.reservationId(), purchase -> null);
        assertEquals(Outcome.ABANDONED, pending(booking).outcome());
        var legacy = admitted(false);
        purchases.update(legacy.reservationId(), purchase -> {
            purchase.reservation().abandon(ApprovalTransmission.NOT_SENT);
            return null;
        });
        assertEquals(0, workCount(legacy));
    }

    @Test
    @DisplayName("재기록은 최초 이벤트와 시각을 보존하고 다른 근거나 잘못된 완료 표시는 거절한다")
    void keepsFirstWorkAndGuardsRegisteredMarker() {
        var booking = admitted();
        app.getBean(CheckoutFlow.class).abandon(booking.reservationId(), booking.buyer());
        CheckoutReleaseWork original = pending(booking);
        var transactions = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
        var replay = new CheckoutReleaseWork(original.entryId(), original.screeningId(), original.buyerId(),
                original.reservationId(), original.orderId(), original.outcome(), original.occurredAt().plusSeconds(5),
                UUID.randomUUID().toString());
        transactions.executeWithoutResult(status -> releases.record(replay));
        assertEquals(original, pending(booking));
        var conflicting = new CheckoutReleaseWork(original.entryId(), original.screeningId(), "other buyer",
                original.reservationId(), original.orderId(), original.outcome(), original.occurredAt(),
                UUID.randomUUID().toString());
        assertThrows(RuntimeException.class, () -> transactions.executeWithoutResult(status -> releases.record(conflicting)));
        Instant registeredAt = original.occurredAt().plusSeconds(1);
        releases.markRegistered(replay, registeredAt);
        assertEquals(original, pending(booking));
        releases.markRegistered(original, registeredAt);
        releases.markRegistered(original, registeredAt.plusSeconds(1));
        assertFalse(isPending(booking));
        assertEquals(registeredAt, jdbc.sql("SELECT registered_at FROM checkout_release_work WHERE entry_id = ?")
                .param(booking.entry()).query(java.time.OffsetDateTime.class).single().toInstant());
    }

    private void hold(Booking booking) {
        purchases.update(booking.reservationId(), purchase -> {
            var reservation = purchase.reservation();
            assertTrue(reservation.selectTickets(0, 2, 10, booking.now()));
            assertTrue(reservation.confirmHold(new Reservation.HoldEvidence(UUID.randomUUID().toString(),
                    booking.screening(), booking.reservationId(), 1, 2), booking.now()));
            return null;
        });
    }

    private void approve(Booking booking, ApprovalOutcome outcome) {
        purchases.update(booking.reservationId(), purchase -> {
            var reservation = purchase.reservation();
            var held = reservation.hold().orElseThrow();
            var evidence = new Reservation.SaleEvidence(held.holdId(), booking.screening(), booking.reservationId(), 2);
            assertTrue(reservation.recordApproval(new Reservation.ApprovalEvidence(reservation.orderId(), evidence,
                    reservation.orderTotal().orElseThrow(), outcome)));
            return null;
        });
    }

    private void sell(Booking booking) {
        purchases.update(booking.reservationId(), purchase -> {
            var reservation = purchase.reservation();
            var evidence = reservation.saleToConfirm().orElseThrow();
            var target = new SaleTarget(evidence.holdId(), booking.screening(), booking.reservationId(),
                    new TicketQuantity(evidence.quantity()));
            sales.sell(target, target);
            assertTrue(reservation.confirmSale(evidence));
            return null;
        });
    }

    private void failCommitOfWork(Booking booking, Runnable command) {
        jdbc.sql("""
                CREATE FUNCTION reject_checkout_release_commit() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'forced release commit failure' USING ERRCODE = '23514';
                END;
                $$
                """).update();
        jdbc.sql("""
                CREATE CONSTRAINT TRIGGER reject_checkout_release_commit
                AFTER INSERT ON checkout_release_work DEFERRABLE INITIALLY DEFERRED
                FOR EACH ROW WHEN (NEW.entry_id = '%s') EXECUTE FUNCTION reject_checkout_release_commit()
                """.formatted(booking.entry())).update();
        try {
            Throwable failure = assertThrows(RuntimeException.class, command::run);
            while (failure.getCause() != null) {
                failure = failure.getCause();
            }
            assertTrue(failure.getMessage().contains("forced release commit failure"), failure.toString());
        } finally {
            jdbc.sql("DROP TRIGGER reject_checkout_release_commit ON checkout_release_work").update();
            jdbc.sql("DROP FUNCTION reject_checkout_release_commit()").update();
        }
    }

    private CheckoutReleaseWork pending(Booking booking) {
        return releases.pending(null, 100).stream().filter(work -> work.entryId().equals(booking.entry()))
                .findFirst().orElseThrow();
    }

    private boolean isPending(Booking booking) {
        return releases.pending(null, 100).stream().anyMatch(work -> work.entryId().equals(booking.entry()));
    }

    private int saleCount(Booking booking) {
        return jdbc.sql("SELECT count(*) FROM screening_sale WHERE reservation_id = ?")
                .param(booking.reservationId()).query(Integer.class).single();
    }

    private int workCount(Booking booking) {
        return jdbc.sql("SELECT count(*) FROM checkout_release_work WHERE entry_id = ?")
                .param(booking.entry()).query(Integer.class).single();
    }

    private Reservation.Status status(Booking booking) {
        return reservation(booking).status();
    }

    private Reservation reservation(Booking booking) {
        return purchases.find(booking.reservationId()).orElseThrow().reservation();
    }

    private Booking admitted() {
        return admitted(true);
    }

    private Booking admitted(boolean split) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        String screening = UUID.randomUUID().toString();
        String buyer = UUID.randomUUID().toString();
        String entry = UUID.randomUUID().toString();
        jdbc.sql("""
                INSERT INTO screening (screening_id, opens_at, closes_at, starts_at, total_quantity,
                    registered_at, checkout_capacity, waiting_limit)
                VALUES (?, now() - interval '1 hour', now() + interval '1 hour',
                    now() + interval '2 hours', 10, now(), 2, 20)
                """).param(screening).update();
        jdbc.sql("INSERT INTO screening_stock (screening_id, total_quantity, sold_quantity) VALUES (?, 10, 0)")
                .param(screening).update();
        if (!split) {
            String reservation = UUID.randomUUID().toString();
            purchases.initialize(new AdmittedEntry(entry, buyer, screening, reservation, UUID.randomUUID().toString(),
                    now, now.plusSeconds(3600), now.plusSeconds(300)));
            return new Booking(entry, buyer, screening, reservation, now);
        }
        var preparations = app.getBean(SplitAdmissionPreparations.class);
        var identity = new Identity(entry, screening, buyer);
        preparations.prepare(identity);
        var prepared = preparations.confirm(identity, now).preparation();
        return new Booking(entry, buyer, screening, prepared.confirmation().orElseThrow().reservationId(), now);
    }

    private record Booking(String entry, String buyer, String screening, String reservationId, Instant now) {
    }
}
