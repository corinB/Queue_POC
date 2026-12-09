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
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.Optional;

import static com.example.ticketing.payments.approval.domain.vo.ReconciliationResult.APPROVED;
import static com.example.ticketing.payments.approval.domain.vo.ReconciliationResult.DECLINED;
import static com.example.ticketing.payments.approval.domain.vo.ReconciliationResult.INCONCLUSIVE;
import static com.example.ticketing.payments.approval.domain.vo.ReconciliationResult.RETRYABLE_INCONCLUSIVE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("주문별 결제 승인")
class PaymentTest {
    private static final Instant DEADLINE = Instant.parse("2026-12-09T19:00:00Z");
    private static final Instant JUST_BEFORE_DEADLINE = DEADLINE.minusNanos(1);
    private static final Instant FIRST_CLICK = DEADLINE.minusSeconds(60);
    private static final ApprovalTransaction ORIGINAL =
            new ApprovalTransaction("order-1", "pg-1", "approval-1", 20_000);

    @ParameterizedTest(name = "주문 금액 {0}원")
    @ValueSource(longs = {0, -1})
    @DisplayName("양의 원화 금액만 결제할 수 있다")
    void requiresPositiveAmount(long amountInWon) {
        assertThrows(IllegalArgumentException.class, () -> new Payment("order-1", amountInWon, DEADLINE));
    }

    @Nested
    @DisplayName("인증 거래와 승인 준비")
    class Authentication {
        @ParameterizedTest(name = "{0}")
        @CsvSource({
                "다른 주문, order-2, 20000",
                "다른 금액, order-1, 30000"
        })
        @DisplayName("인증 주문과 금액이 일치해야 최초 승인 작업을 준비할 수 있다")
        void validatesBeforeBinding(String description, String orderId, long amountInWon) {
            Payment payment = newPayment();

            assertFalse(payment.authenticate(orderId, "wrong-pg", amountInWon));
            assertFalse(payment.prepareApproval(ORIGINAL, true, FIRST_CLICK));
            assertTrue(payment.authenticate("order-1", "pg-1", 20_000));
            assertTrue(payment.prepareApproval(ORIGINAL, true, FIRST_CLICK));
        }

        @Test
        @DisplayName("이미 연결된 원거래를 다른 키의 인증 거래로 바꿀 수 없다")
        void preservesBoundTransaction() {
            Payment payment = authenticatedPayment();

            assertFalse(payment.authenticate("order-1", "pg-2", 20_000));
            assertFalse(payment.prepareApproval(new ApprovalTransaction("order-1", "pg-2", "approval-1", 20_000),
                    true, FIRST_CLICK));
            assertTrue(payment.prepareApproval(ORIGINAL, true, FIRST_CLICK));
        }

        @Test
        @DisplayName("전량 선점 확인 전에는 승인 작업을 준비하지 않는다")
        void requiresFullHold() {
            Payment payment = authenticatedPayment();

            assertFalse(payment.prepareApproval(ORIGINAL, false, FIRST_CLICK));
            assertTrue(payment.approvalTransaction().isEmpty());
            assertEquals(Payment.Status.AUTHENTICATED, payment.status());
        }
    }

    @Nested
    @DisplayName("최초 승인 전송")
    class FirstDispatch {
        @ParameterizedTest(name = "{0}")
        @CsvSource({
                "기한 직전, 2026-12-09T18:59:59.999999999Z, true",
                "기한 정각, 2026-12-09T19:00:00Z, false",
                "기한 직후, 2026-12-09T19:00:00.000000001Z, false"
        })
        @DisplayName("클릭과 준비를 마쳤어도 실제 최초 전송은 기한 직전까지만 유효하다")
        void usesActualSendTime(String description, Instant sentAt, boolean accepted) {
            Payment payment = preparedPayment();

            assertEquals(Payment.Status.PREPARED, payment.status());
            assertTrue(payment.firstSentAt().isEmpty());
            assertEquals(accepted, payment.canDispatchApproval(sentAt));
            assertEquals(accepted, payment.recordDispatch(ORIGINAL, TransmissionEvidence.sentAt(sentAt)));
            assertEquals(accepted ? Optional.of(sentAt) : Optional.empty(), payment.firstSentAt());
        }

        @Test
        @DisplayName("구매 기한 정각에는 새 클릭을 받아도 최초 승인 작업을 준비하지 않는다")
        void rejectsClickAtDeadline() {
            Payment payment = authenticatedPayment();

            assertFalse(payment.prepareApproval(ORIGINAL, true, DEADLINE));
            assertEquals(Payment.Status.AUTHENTICATED, payment.status());
        }

        @Test
        @DisplayName("확실한 미전송 뒤 연결만 복구되면 대기하고 새 클릭에 원래 승인 키를 사용한다")
        void waitsForFreshClickAfterNonTransmission() {
            Payment payment = preparedPayment();

            assertTrue(payment.recordDispatch(ORIGINAL, TransmissionEvidence.notSent()));
            assertEquals(Payment.Status.NOT_SENT, payment.status());
            assertFalse(payment.canDispatchApproval(JUST_BEFORE_DEADLINE));
            assertFalse(payment.canResendApproval(ORIGINAL));

            ApprovalTransaction changedKey = new ApprovalTransaction("order-1", "pg-1", "approval-2", 20_000);
            assertFalse(payment.prepareApproval(changedKey, true, JUST_BEFORE_DEADLINE));
            assertTrue(payment.prepareApproval(ORIGINAL, true, JUST_BEFORE_DEADLINE));
            assertTrue(payment.recordDispatch(ORIGINAL, TransmissionEvidence.sentAt(JUST_BEFORE_DEADLINE)));
            assertEquals(Payment.Status.IN_PROGRESS, payment.status());
        }

        @Test
        @DisplayName("전송 여부가 모호할 때 조회 실패만으로 미전송을 확정하거나 다시 보내지 않는다")
        void requiresEvidenceForAmbiguousDispatch() {
            Payment payment = preparedPayment();

            assertTrue(payment.recordDispatch(ORIGINAL, TransmissionEvidence.unknown()));
            assertEquals(Payment.Update.UNCHANGED, payment.reconcileApproval(ORIGINAL, RETRYABLE_INCONCLUSIVE));
            assertEquals(Payment.Status.TRANSMISSION_UNKNOWN, payment.status());
            assertFalse(payment.prepareApproval(ORIGINAL, true, JUST_BEFORE_DEADLINE));
            assertFalse(payment.canResendApproval(ORIGINAL));

            assertTrue(payment.recordDispatch(ORIGINAL, TransmissionEvidence.notSent()));
            assertEquals(Payment.Status.NOT_SENT, payment.status());
        }

        @Test
        @DisplayName("모호했던 최초 전송의 시각이 기한 전임을 확인하면 같은 작업의 최종 결과를 반영한다")
        void resolvesAmbiguousDispatchFromVerifiedSendTime() {
            Payment payment = preparedPayment();
            payment.recordDispatch(ORIGINAL, TransmissionEvidence.unknown());

            assertEquals(Payment.Update.CONFLICT, payment.reconcileApproval(ORIGINAL, APPROVED));
            assertTrue(payment.recordDispatch(ORIGINAL, TransmissionEvidence.sentAt(JUST_BEFORE_DEADLINE)));
            assertEquals(Payment.Update.CONFIRMED, payment.reconcileApproval(ORIGINAL, APPROVED));
            assertEquals(Payment.Status.APPROVED, payment.status());
        }
    }

    @Nested
    @DisplayName("승인 결과 확인과 재전송")
    class Reconciliation {
        @Test
        @DisplayName("응답 유실로는 시도 중이고 실제 대사로도 판단할 수 없을 때만 미확인이다")
        void changesToUnresolvedOnlyAfterLookup() {
            Payment payment = sentPayment();

            assertEquals(Payment.Status.IN_PROGRESS, payment.status());
            assertEquals(Payment.Update.CONFLICT, payment.confirmApproval(ORIGINAL, INCONCLUSIVE));
            assertEquals(Payment.Status.IN_PROGRESS, payment.status());

            assertEquals(Payment.Update.INCONCLUSIVE, payment.reconcileApproval(ORIGINAL, INCONCLUSIVE));
            assertEquals(Payment.Status.UNRESOLVED, payment.status());
        }

        @Test
        @DisplayName("첫 대사에서 확인한 승인은 미확인 경위 없이 확정된다")
        void confirmsFromFirstLookup() {
            Payment payment = sentPayment();

            assertEquals(Payment.Update.CONFIRMED, payment.reconcileApproval(ORIGINAL, APPROVED));
            assertEquals(Optional.of(new TransactionConfirmation(APPROVED,
                    TransactionConfirmation.Source.RECONCILIATION, false)), payment.approvalConfirmation());
            assertFalse(payment.canResendApproval(ORIGINAL));
        }

        @Test
        @DisplayName("일시 장애 뒤 매번 원거래를 조회한 같은 작업만 최대 세 번 더 보낸다")
        void needsLookupForEveryResendAndCanStillResolveAfterThree() {
            Payment payment = sentPayment();

            assertFalse(payment.recordApprovalResend(ORIGINAL));
            payment.reconcileApproval(ORIGINAL, INCONCLUSIVE);
            assertFalse(payment.recordApprovalResend(ORIGINAL));
            for (int attempt = 0; attempt < 3; attempt++) {
                assertEquals(Payment.Update.INCONCLUSIVE, payment.reconcileApproval(ORIGINAL, RETRYABLE_INCONCLUSIVE));
                assertTrue(payment.recordApprovalResend(ORIGINAL));
                assertFalse(payment.recordApprovalResend(ORIGINAL));
            }

            payment.reconcileApproval(ORIGINAL, RETRYABLE_INCONCLUSIVE);
            assertFalse(payment.canResendApproval(ORIGINAL));
            assertFalse(payment.recordApprovalResend(ORIGINAL));
            assertEquals(Payment.Update.RESOLVED, payment.reconcileApproval(ORIGINAL, APPROVED));
            assertEquals(Optional.of(new TransactionConfirmation(APPROVED,
                    TransactionConfirmation.Source.RECONCILIATION, true)), payment.approvalConfirmation());
        }

        @Test
        @DisplayName("명시적 거절 뒤 같은 대사 결과는 유지하고 승인은 충돌로 처리한다")
        void preservesExplicitDecline() {
            Payment payment = sentPayment();

            assertEquals(Payment.Update.CONFIRMED, payment.confirmApproval(ORIGINAL, DECLINED));
            assertEquals(Payment.Update.UNCHANGED, payment.reconcileApproval(ORIGINAL, DECLINED));
            assertEquals(Payment.Update.CONFLICT, payment.reconcileApproval(ORIGINAL, APPROVED));
            assertFalse(payment.recordApprovalResend(ORIGINAL));
            assertEquals(Payment.Status.DECLINED, payment.status());
            assertEquals(Optional.of(new TransactionConfirmation(DECLINED,
                    TransactionConfirmation.Source.RESPONSE, false)), payment.approvalConfirmation());
        }

        @ParameterizedTest(name = "{0}")
        @CsvSource({
                "다른 주문, order-2, pg-1, approval-1, 20000",
                "다른 PG 거래, order-1, pg-2, approval-1, 20000",
                "다른 승인 키, order-1, pg-1, approval-2, 20000",
                "다른 금액, order-1, pg-1, approval-1, 30000"
        })
        @DisplayName("원거래 일부라도 불일치하면 재전송과 결과 변경을 막는다")
        void rejectsMismatchedResult(String description, String orderId, String pgKey, String approvalKey,
                                     long amountInWon) {
            Payment payment = sentPayment();
            ApprovalTransaction mismatch = new ApprovalTransaction(orderId, pgKey, approvalKey, amountInWon);

            payment.reconcileApproval(ORIGINAL, RETRYABLE_INCONCLUSIVE);
            assertFalse(payment.recordApprovalResend(mismatch));
            assertEquals(Payment.Update.CONFLICT, payment.reconcileApproval(mismatch, APPROVED));
            assertEquals(Payment.Update.RESOLVED, payment.reconcileApproval(ORIGINAL, APPROVED));
            assertEquals(Payment.Update.CONFLICT, payment.confirmApproval(ORIGINAL, DECLINED));
            assertEquals(Payment.Status.APPROVED, payment.status());
        }
    }

    private Payment newPayment() {
        return new Payment("order-1", 20_000, DEADLINE);
    }

    @Test
    @DisplayName("저장 상태에서 최초 전송 증거, 추가 전송 한도와 과거 환불의 결과를 복원한다")
    void restoresInFlightEvidenceAndRefundHistory() {
        Payment payment = preparedPayment();
        payment.recordDispatch(ORIGINAL, TransmissionEvidence.unknown());
        Payment ambiguous = Payment.restore(payment.snapshot());
        assertEquals(Payment.Status.TRANSMISSION_UNKNOWN, ambiguous.status());
        assertFalse(ambiguous.canDispatchApproval(JUST_BEFORE_DEADLINE));

        ambiguous.recordDispatch(ORIGINAL, TransmissionEvidence.sentAt(JUST_BEFORE_DEADLINE));
        for (int attempt = 0; attempt < 2; attempt++) {
            ambiguous.reconcileApproval(ORIGINAL, RETRYABLE_INCONCLUSIVE);
            ambiguous.recordApprovalResend(ORIGINAL);
        }
        ambiguous.reconcileApproval(ORIGINAL, RETRYABLE_INCONCLUSIVE);
        Payment restored = Payment.restore(ambiguous.snapshot());
        assertEquals(Optional.of(JUST_BEFORE_DEADLINE), restored.firstSentAt());
        assertTrue(restored.recordApprovalResend(ORIGINAL));
        restored.reconcileApproval(ORIGINAL, RETRYABLE_INCONCLUSIVE);
        assertFalse(restored.recordApprovalResend(ORIGINAL));
        assertEquals(Payment.Update.RESOLVED, restored.reconcileApproval(ORIGINAL, APPROVED));

        RefundTransaction first = new RefundTransaction("order-1", "pg-1", "refund-1", 20_000);
        RefundTransaction second = new RefundTransaction("order-1", "pg-1", "refund-2", 20_000);
        restored.requestFullRefund(first, DEADLINE, DEADLINE, true);
        restored.confirmRefund(first, DECLINED);
        restored.requestFullRefund(second, DEADLINE, DEADLINE, true);
        Payment withRefunds = Payment.restore(restored.snapshot());
        assertEquals(Payment.Update.CONFLICT, withRefunds.confirmRefund(first, APPROVED));
        assertEquals(Payment.Update.CONFIRMED, withRefunds.confirmRefund(second, APPROVED));
        assertEquals(Refund.Status.DECLINED, withRefunds.requestFullRefund(first, DEADLINE, DEADLINE, true)
                .orElseThrow().status());
    }

    private Payment authenticatedPayment() {
        Payment payment = newPayment();
        payment.authenticate("order-1", "pg-1", 20_000);
        return payment;
    }

    private Payment preparedPayment() {
        Payment payment = authenticatedPayment();
        payment.prepareApproval(ORIGINAL, true, FIRST_CLICK);
        return payment;
    }

    private Payment sentPayment() {
        Payment payment = preparedPayment();
        payment.recordDispatch(ORIGINAL, TransmissionEvidence.sentAt(JUST_BEFORE_DEADLINE));
        return payment;
    }
}
