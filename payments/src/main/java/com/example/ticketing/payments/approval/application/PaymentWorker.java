package com.example.ticketing.payments.approval.application;

import com.example.ticketing.payments.approval.domain.model.Payment;
import com.example.ticketing.payments.approval.domain.vo.ReconciliationResult;
import com.example.ticketing.payments.approval.domain.vo.TransmissionEvidence;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import static com.example.ticketing.payments.approval.application.PaymentWork.Kind.APPROVAL;
import static com.example.ticketing.payments.approval.application.PaymentWork.Status.*;

@Component
@RequiredArgsConstructor
public class PaymentWorker {
    private final PaymentWorkStore store;
    private final PgGateway pg;
    private final Clock clock;
    private final Settings settings;

    @Scheduled(fixedDelayString = "${payments.work.interval-ms:100}")
    public void runOnce() {
        Instant now = clock.instant();
        store.claim(now, now.plus(settings.leaseDuration())).ifPresent(this::process);
    }

    public void tryStartApproval(String orderId, String attemptId) {
        Instant now = clock.instant();
        store.claimApproval(orderId, attemptId, now, now.plus(settings.leaseDuration())).ifPresent(this::process);
    }

    private void process(PaymentWorkStore.Claim claim) {
        try {
            if (claim.work().status() == ACCEPTED) {
                start(claim);
            } else {
                recover(claim);
            }
        } finally {
            store.release(claim, clock.instant().plus(settings.recoveryDelay()));
        }
    }

    private void start(PaymentWorkStore.Claim claim) {
        PaymentWork work = claim.work();
        if (work.request().kind() == APPROVAL) {
            if (!clock.instant().isBefore(work.request().cutoff())) {
                store.change(claim, (payment, saved) -> saved.status(NOT_SENT));
                return;
            }
            PgGateway.Reply<PgGateway.Authentication> auth = pg.authentication(work.request().pgPaymentKey());
            if (auth.status() == PgGateway.Status.TEMPORARY || auth.status() == PgGateway.Status.NOT_SENT) {
                return;
            }
            store.change(claim, (payment, saved) -> prepareApproval(payment, saved, auth))
                    .filter(saved -> saved.status() == CONFIRMING_TRANSMISSION)
                    .ifPresent(saved -> dispatch(claim, saved, false));
            return;
        }

        store.change(claim, (payment, saved) -> payment.recordRefundDispatch(saved.refund(), TransmissionEvidence.Status.UNKNOWN)
                ? saved.status(CONFIRMING_REFUND) : null).ifPresent(saved -> dispatch(claim, saved, false));
    }

    private PaymentWork prepareApproval(Payment payment, PaymentWork work, PgGateway.Reply<PgGateway.Authentication> auth) {
        if (auth.status() != PgGateway.Status.OK || !payment.authenticate(auth.value().orderId(), auth.value().pgPaymentKey(),
                auth.value().amountInWon()) || !payment.prepareApproval(work.approval(), true, work.request().acceptedAt())) {
            return work.status(NOT_SENT);
        }
        if (!payment.canDispatchApproval(clock.instant())) {
            payment.recordDispatch(work.approval(), TransmissionEvidence.notSent());
            return work.status(NOT_SENT);
        }
        payment.recordDispatch(work.approval(), TransmissionEvidence.unknown());
        return work.status(CONFIRMING_TRANSMISSION);
    }

    private void dispatch(PaymentWorkStore.Claim claim, PaymentWork work, boolean resend) {
        PgGateway.DispatchWitness witness = at -> store.change(claim,
                (payment, saved) -> authorizePublication(payment, saved, at, resend)).isPresent();
        PgGateway.Reply<PgGateway.Decision> reply = work.request().kind() == APPROVAL
                ? pg.sendApproval(work.approval(), resend ? null : work.request().cutoff(), witness)
                : pg.sendRefund(work.refund(), work.approvalKey(), witness);
        store.change(claim, (payment, saved) -> acceptReply(payment, saved, reply, resend));
    }

    private PaymentWork authorizePublication(Payment payment, PaymentWork work, Instant at, boolean resend) {
        if (work.status().isFinal()) {
            return null;
        }
        if (resend) {
            return recordResend(payment, work) ? work : null;
        }
        boolean waitingForPublication = work.request().kind() == APPROVAL
                ? work.status() == CONFIRMING_TRANSMISSION : work.status() == CONFIRMING_REFUND;
        return waitingForPublication && work.publicationAttemptAt() == null ? work.publicationAttemptAt(at) : null;
    }

    private PaymentWork acceptReply(Payment payment, PaymentWork work, PgGateway.Reply<PgGateway.Decision> reply,
                                    boolean resend) {
        if (!resend && (reply.status() == PgGateway.Status.NOT_SENT || work.publicationAttemptAt() == null)) {
            return markNotSent(payment, work);
        }
        if (!resend && reply.bodyPublishedAt() != null && reply.responseReceived()
                && (reply.status() == PgGateway.Status.OK || reply.status() == PgGateway.Status.TEMPORARY)) {
            work = markSent(payment, work, reply.bodyPublishedAt(), reply.status() == PgGateway.Status.TEMPORARY);
        }
        if (reply.status() == PgGateway.Status.OK) {
            return applyDecision(payment, work, reply.value(), false);
        }
        if (resend && reply.status() != PgGateway.Status.TEMPORARY && reply.status() != PgGateway.Status.NOT_SENT) {
            return work.withoutRetry();
        }
        return work;
    }

    private void recover(PaymentWorkStore.Claim claim) {
        PaymentWork work = claim.work();
        if (work.firstSentAt() == null && work.publicationAttemptAt() == null) {
            store.change(claim, this::markNotSent);
            return;
        }
        PgGateway.Reply<PgGateway.Decision> reply = work.request().kind() == APPROVAL ? pg.approval(work.approval())
                : pg.refund(work.refund(), work.approvalKey());
        if (reply.status() == PgGateway.Status.OK) {
            store.change(claim, (payment, saved) -> confirmRecovered(payment, saved.lookedUp(clock.instant(), reply.status()), reply.value()));
        } else if (reply.status() == PgGateway.Status.MISSING) {
            store.change(claim, (payment, saved) -> {
                PaymentWork lookedUp = saved.lookedUp(clock.instant(), reply.status());
                return saved.firstSentAt() == null ? lookedUp : recordMissing(payment, lookedUp);
            }).ifPresent(saved -> {
                if (saved.firstSentAt() != null && saved.temporaryFailure()) {
                    dispatch(claim, saved, true);
                }
            });
        }
    }

    private PaymentWork markNotSent(Payment payment, PaymentWork work) {
        if (work.request().kind() == APPROVAL) {
            payment.recordDispatch(work.approval(), TransmissionEvidence.notSent());
            return work.publicationAttemptAt(null).status(NOT_SENT);
        }
        payment.recordRefundDispatch(work.refund(), TransmissionEvidence.Status.NOT_SENT);
        return work.publicationAttemptAt(null).status(ACCEPTED);
    }

    private PaymentWork markSent(Payment payment, PaymentWork work, Instant sentAt, boolean temporaryFailure) {
        boolean recorded = work.request().kind() == APPROVAL
                ? payment.recordDispatch(work.approval(), TransmissionEvidence.sentAt(sentAt))
                : payment.recordRefundDispatch(work.refund(), TransmissionEvidence.Status.SENT);
        return recorded ? work.sentAt(sentAt, temporaryFailure) : work;
    }

    private PaymentWork confirmRecovered(Payment payment, PaymentWork work, PgGateway.Decision result) {
        if (work.firstSentAt() == null) {
            Instant publication = work.publicationAttemptAt();
            if (publication == null || result.decidedAt().isBefore(publication)) {
                return work;
            }
            work = markSent(payment, work, publication, false);
        }
        return applyDecision(payment, work, result, true);
    }

    private PaymentWork recordMissing(Payment payment, PaymentWork work) {
        ReconciliationResult result = work.temporaryFailure() ? ReconciliationResult.RETRYABLE_INCONCLUSIVE
                : ReconciliationResult.INCONCLUSIVE;
        if (work.request().kind() == APPROVAL) {
            payment.reconcileApproval(work.approval(), result);
            return payment.canResendApproval(work.approval()) ? work : work.withoutRetry();
        }
        payment.reconcileRefund(work.refund(), result);
        PaymentWork unresolved = work.status(UNKNOWN);
        return payment.canResendRefund(work.refund()) ? unresolved : unresolved.withoutRetry();
    }

    private boolean recordResend(Payment payment, PaymentWork work) {
        return work.request().kind() == APPROVAL ? payment.recordApprovalResend(work.approval())
                : payment.recordRefundResend(work.refund());
    }

    private PaymentWork applyDecision(Payment payment, PaymentWork work, PgGateway.Decision result, boolean reconciled) {
        Payment.Update update;
        if (work.request().kind() == APPROVAL) {
            update = reconciled ? payment.reconcileApproval(work.approval(), result.result())
                    : payment.confirmApproval(work.approval(), result.result());
        } else {
            update = reconciled ? payment.reconcileRefund(work.refund(), result.result())
                    : payment.confirmRefund(work.refund(), result.result());
        }
        if (update != Payment.Update.CONFIRMED && update != Payment.Update.RESOLVED) {
            return work;
        }
        PaymentWork.Status finalStatus = result.result() == ReconciliationResult.APPROVED ? APPROVED : DECLINED;
        return work.confirmed(finalStatus, clock.instant());
    }

    public record Settings(Duration leaseDuration, Duration recoveryDelay) {
    }
}
