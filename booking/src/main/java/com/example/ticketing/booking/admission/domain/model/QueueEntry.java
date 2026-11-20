package com.example.ticketing.booking.admission.domain.model;

import com.example.ticketing.booking.admission.domain.vo.QueueNumber;

import java.time.Instant;
import java.util.Objects;

public final class QueueEntry {
    private final String screeningId;
    private final String entryId;
    private final QueueNumber number;
    private Instant admissionAuthorizedAt;
    private Status status = Status.WAITING;

    QueueEntry(String screeningId, String entryId, QueueNumber number) {
        Objects.requireNonNull(entryId, "신청 ID는 필수입니다");
        if (entryId.isBlank()) {
            throw new IllegalArgumentException("신청 ID는 비어 있거나 공백일 수 없습니다");
        }

        this.screeningId = screeningId;
        this.entryId = entryId;
        this.number = number;
    }

    String screeningId() {
        return screeningId;
    }

    public String entryId() {
        return entryId;
    }

    public QueueNumber number() {
        return number;
    }

    public boolean isWaiting() {
        return status == Status.WAITING;
    }

    public boolean isCheckingOut() {
        return status == Status.CHECKING_OUT;
    }

    void markReturned() {
        if (isWaiting()) {
            status = Status.RETURNED;
        }
    }

    public boolean isPreparing() {
        return status == Status.PREPARING;
    }

    public boolean isClosing() {
        return status == Status.CLOSING;
    }

    void markPreparing() {
        status = Status.PREPARING;
    }

    void markClosing() {
        status = Status.CLOSING;
    }

    Instant authorizeAdmission(Instant now) {
        if (admissionAuthorizedAt == null) {
            admissionAuthorizedAt = now;
        }
        return admissionAuthorizedAt;
    }

    boolean matchesAuthorization(Instant admittedAt) {
        return admissionAuthorizedAt != null && admissionAuthorizedAt.equals(admittedAt);
    }

    void markAdmitted() {
        status = Status.CHECKING_OUT;
    }

    void markCheckoutFinished() {
        status = Status.CHECKOUT_FINISHED;
    }

    private enum Status {
        WAITING, RETURNED, PREPARING, CLOSING, CHECKING_OUT, CHECKOUT_FINISHED
    }
}
