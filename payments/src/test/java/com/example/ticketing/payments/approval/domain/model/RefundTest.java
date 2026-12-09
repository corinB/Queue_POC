package com.example.ticketing.payments.approval.domain.model;

import com.example.ticketing.payments.approval.domain.vo.ApprovalTransaction;
import com.example.ticketing.payments.approval.domain.vo.RefundTransaction;
import com.example.ticketing.payments.approval.domain.vo.TransactionConfirmation;
import com.example.ticketing.payments.approval.domain.vo.TransmissionEvidence;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.util.Optional;

import static com.example.ticketing.payments.approval.domain.vo.ReconciliationResult.APPROVED;
import static com.example.ticketing.payments.approval.domain.vo.ReconciliationResult.DECLINED;
import static com.example.ticketing.payments.approval.domain.vo.ReconciliationResult.INCONCLUSIVE;
import static com.example.ticketing.payments.approval.domain.vo.ReconciliationResult.RETRYABLE_INCONCLUSIVE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("승인 원금 전액 환불")
class RefundTest {
    private static final Instant PURCHASE_AT = Instant.parse("2026-12-09T18:43:00Z");
    private static final Instant PURCHASE_DEADLINE = Instant.parse("2026-12-09T18:45:00Z");
    private static final Instant REFUND_CUTOFF = Instant.parse("2026-12-09T18:50:00Z");
    private static final Instant AFTER_CUTOFF = REFUND_CUTOFF.plusNanos(1);
    private static final ApprovalTransaction APPROVAL = new ApprovalTransaction("order-1", "pg-1", "approval-1", 30_000);
    private static final RefundTransaction FIRST_REFUND = new RefundTransaction("order-1", "pg-1", "refund-1", 30_000);
    private static final RefundTransaction SECOND_REFUND = new RefundTransaction("order-1", "pg-1", "refund-2", 30_000);

    @Nested
    @DisplayName("원승인과 환불 접수")
    class Request {
        @ParameterizedTest(name = "{0}")
        @CsvSource({
                "다른 주문, order-2, pg-1, refund-1, 30000",
                "다른 PG 거래, order-1, pg-2, refund-1, 30000",
                "승인 키 재사용, order-1, pg-1, approval-1, 30000",
                "부분 환불, order-1, pg-1, refund-1, 20000",
                "원금 초과, order-1, pg-1, refund-1, 40000"
        })
        @DisplayName("같은 원승인에 연결되는 새 환불 ID와 승인 원금 전부만 받는다")
        void validatesOriginalAndFullAmount(String description, String orderId, String pgKey, String refundId,
                                            long amountInWon) {
            Payment payment = approvedPayment();
            RefundTransaction mismatch = new RefundTransaction(orderId, pgKey, refundId, amountInWon);

            assertTrue(request(payment, mismatch, REFUND_CUTOFF).isEmpty());
            assertTrue(request(payment, FIRST_REFUND, REFUND_CUTOFF).isPresent());
        }

        @Test
        @DisplayName("원거래가 승인되기 전에는 환불 작업을 등록하지 않는다")
        void requiresConfirmedApproval() {
            Payment payment = sentPayment();

            assertTrue(request(payment, FIRST_REFUND, REFUND_CUTOFF).isEmpty());
            payment.confirmApproval(APPROVAL, APPROVED);
            assertTrue(request(payment, FIRST_REFUND, REFUND_CUTOFF).isPresent());
        }

        @Test
        @DisplayName("마감 정각 접수는 발급을 기다렸다가 최초 접수 시각과 환불 ID로 처리한다")
        void honorsOriginalCutoffWhenIssuanceWasDelayed() {
            Payment payment = approvedPayment();

            assertTrue(payment.requestFullRefund(FIRST_REFUND, REFUND_CUTOFF, REFUND_CUTOFF, false).isEmpty());
            assertTrue(request(payment, FIRST_REFUND, AFTER_CUTOFF).isEmpty());

            Optional<Refund> registered = request(payment, FIRST_REFUND, REFUND_CUTOFF);
            assertTrue(registered.isPresent());
            Refund refund = registered.orElseThrow();
            assertEquals(REFUND_CUTOFF, refund.acceptedAt());
            assertEquals(FIRST_REFUND, refund.transaction());
            assertEquals(Refund.Status.IN_PROGRESS, refund.status());
            assertTrue(refund.canDispatch());
        }

        @Test
        @DisplayName("같은 환불 ID는 원래 진행 건을 돌려주고 진행 중에는 새 환불을 막는다")
        void preservesPendingRequestOnRedelivery() {
            Payment payment = approvedPayment();
            Optional<Refund> registered = request(payment, FIRST_REFUND, REFUND_CUTOFF);
            assertTrue(registered.isPresent());
            Refund refund = registered.orElseThrow();

            assertSame(refund, request(payment, FIRST_REFUND, AFTER_CUTOFF).orElseThrow());
            assertTrue(request(payment, SECOND_REFUND, REFUND_CUTOFF).isEmpty());
            RefundTransaction differentAmount = new RefundTransaction("order-1", "pg-1", "refund-1", 20_000);
            assertTrue(request(payment, differentAmount, REFUND_CUTOFF).isEmpty());
            assertEquals(REFUND_CUTOFF, refund.acceptedAt());
        }
    }

    @Nested
    @DisplayName("원거래 확인과 복구")
    class Reconciliation {
        @Test
        @DisplayName("응답 유실은 시도 중이고 대사 후 미확인을 거쳐 늦은 전액 승인을 적용한다")
        void resolvesAfterDeadlineAndPreservesFinalResult() {
            Payment payment = approvedPayment();
            Refund refund = registerAndDispatch(payment, FIRST_REFUND);

            assertEquals(Refund.Status.IN_PROGRESS, refund.status());
            assertEquals(Payment.Update.INCONCLUSIVE, payment.reconcileRefund(FIRST_REFUND, INCONCLUSIVE));
            assertEquals(Refund.Status.UNRESOLVED, refund.status());
            assertTrue(request(payment, SECOND_REFUND, REFUND_CUTOFF).isEmpty());

            assertEquals(Payment.Update.RESOLVED, payment.reconcileRefund(FIRST_REFUND, APPROVED));
            assertEquals(Payment.Update.UNCHANGED, payment.confirmRefund(FIRST_REFUND, APPROVED));
            assertEquals(Payment.Update.CONFLICT, payment.confirmRefund(FIRST_REFUND, DECLINED));
            assertEquals(Refund.Status.APPROVED, refund.status());
            assertEquals(Optional.of(new TransactionConfirmation(APPROVED,
                    TransactionConfirmation.Source.RECONCILIATION, true)), refund.confirmation());
            assertTrue(request(payment, SECOND_REFUND, REFUND_CUTOFF).isEmpty());
        }

        @Test
        @DisplayName("거절 뒤 기한 내 새 ID를 받고 이전 ID의 늦은 결과는 그 이력에만 적용한다")
        void retainsDeclinedRefundWhenOpeningAnother() {
            Payment payment = approvedPayment();
            Refund declined = registerAndDispatch(payment, FIRST_REFUND);
            payment.reconcileRefund(FIRST_REFUND, INCONCLUSIVE);

            assertEquals(Payment.Update.RESOLVED, payment.reconcileRefund(FIRST_REFUND, DECLINED));
            assertTrue(request(payment, SECOND_REFUND, AFTER_CUTOFF).isEmpty());
            Optional<Refund> registered = request(payment, SECOND_REFUND, REFUND_CUTOFF);
            assertTrue(registered.isPresent());
            Refund second = registered.orElseThrow();

            assertSame(declined, request(payment, FIRST_REFUND, AFTER_CUTOFF).orElseThrow());
            assertEquals(Payment.Update.UNCHANGED, payment.confirmRefund(FIRST_REFUND, DECLINED));
            assertEquals(Payment.Update.CONFLICT, payment.reconcileRefund(FIRST_REFUND, APPROVED));
            assertEquals(Refund.Status.DECLINED, declined.status());
            assertEquals(Refund.Status.IN_PROGRESS, second.status());
        }

        @Test
        @DisplayName("다른 환불 원거래의 최종 응답은 원래 요청에 적용하지 않는다")
        void rejectsMismatchedRefundResult() {
            Payment payment = approvedPayment();
            Refund refund = registerAndDispatch(payment, FIRST_REFUND);
            RefundTransaction mismatch = new RefundTransaction("order-1", "pg-2", "refund-1", 30_000);

            assertEquals(Payment.Update.CONFLICT, payment.confirmRefund(mismatch, APPROVED));
            assertEquals(Refund.Status.IN_PROGRESS, refund.status());
            assertEquals(Payment.Update.CONFIRMED, payment.confirmRefund(FIRST_REFUND, APPROVED));
        }

        @Test
        @DisplayName("환불도 최초 전송 후 원거래를 먼저 조회하고 같은 ID로 세 번만 더 보낸다")
        void appliesSameRetryLimitToRefunds() {
            Payment payment = approvedPayment();
            Optional<Refund> registered = request(payment, FIRST_REFUND, REFUND_CUTOFF);
            assertTrue(registered.isPresent());
            Refund refund = registered.orElseThrow();

            assertTrue(payment.recordRefundDispatch(FIRST_REFUND, TransmissionEvidence.Status.UNKNOWN));
            assertFalse(refund.canDispatch());
            assertFalse(payment.recordRefundResend(FIRST_REFUND));
            assertTrue(payment.recordRefundDispatch(FIRST_REFUND, TransmissionEvidence.Status.SENT));
            assertFalse(payment.recordRefundResend(FIRST_REFUND));
            for (int attempt = 0; attempt < 3; attempt++) {
                payment.reconcileRefund(FIRST_REFUND, RETRYABLE_INCONCLUSIVE);
                assertTrue(payment.canResendRefund(FIRST_REFUND));
                assertFalse(payment.recordRefundResend(SECOND_REFUND));
                assertTrue(payment.recordRefundResend(FIRST_REFUND));
                assertFalse(payment.recordRefundResend(FIRST_REFUND));
            }

            payment.reconcileRefund(FIRST_REFUND, RETRYABLE_INCONCLUSIVE);
            assertFalse(payment.canResendRefund(FIRST_REFUND));
            assertFalse(payment.recordRefundResend(FIRST_REFUND));
            assertEquals(Payment.Update.RESOLVED, payment.reconcileRefund(FIRST_REFUND, APPROVED));
        }
    }

    private Payment sentPayment() {
        Payment payment = new Payment("order-1", 30_000, PURCHASE_DEADLINE);
        payment.authenticate("order-1", "pg-1", 30_000);
        payment.prepareApproval(APPROVAL, true, PURCHASE_AT);
        payment.recordDispatch(APPROVAL, TransmissionEvidence.sentAt(PURCHASE_AT));
        return payment;
    }

    private Payment approvedPayment() {
        Payment payment = sentPayment();
        payment.confirmApproval(APPROVAL, APPROVED);
        return payment;
    }

    private Optional<Refund> request(Payment payment, RefundTransaction transaction, Instant acceptedAt) {
        return payment.requestFullRefund(transaction, acceptedAt, REFUND_CUTOFF, true);
    }

    private Refund registerAndDispatch(Payment payment, RefundTransaction transaction) {
        Optional<Refund> registered = request(payment, transaction, REFUND_CUTOFF.minusSeconds(1));
        assertTrue(registered.isPresent());
        payment.recordRefundDispatch(transaction, TransmissionEvidence.Status.SENT);
        return registered.orElseThrow();
    }
}
