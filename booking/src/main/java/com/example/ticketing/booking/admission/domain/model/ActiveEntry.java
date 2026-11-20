package com.example.ticketing.booking.admission.domain.model;

import com.example.ticketing.booking.admission.domain.vo.ActiveEntryRef;
import com.example.ticketing.booking.admission.domain.vo.QueueExpiry;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

public final class ActiveEntry {
    private final String buyerId;
    private ActiveEntryRef currentRef;
    private QueueExpiry expiry;
    private Status status = Status.WAITING;

    public ActiveEntry(String buyerId) {
        Objects.requireNonNull(buyerId, "구매자 ID는 필수입니다");
        if (buyerId.isBlank()) {
            throw new IllegalArgumentException("구매자 ID는 비어 있거나 공백일 수 없습니다");
        }
        this.buyerId = buyerId;
    }

    public String buyerId() {
        return buyerId;
    }

    public Optional<ActiveEntryRef> currentRef() {
        return Optional.ofNullable(currentRef);
    }

    public Optional<QueueExpiry> expiry() {
        return Optional.ofNullable(expiry);
    }

    public Registration register(ActiveEntryRef requestedEntry, Instant receivedAt) {
        Objects.requireNonNull(requestedEntry, "신청 참조는 필수입니다");
        if (currentRef != null) {
            if (!currentRef.screeningId().equals(requestedEntry.screeningId())) {
                return Registration.REJECTED;
            }
            return Registration.REUSED;
        }

        expiry = QueueExpiry.startingAt(receivedAt);
        currentRef = requestedEntry;
        return Registration.ACCEPTED;
    }

    public boolean refresh(ActiveEntryRef verifiedEntry, boolean receptionOpen,
                           Instant requestedAt, Instant receivedAt, Duration allowedSkew) {
        Objects.requireNonNull(allowedSkew, "시각 허용 오차는 필수입니다");
        if (allowedSkew.isNegative()) {
            throw new IllegalArgumentException("시각 허용 오차는 음수일 수 없습니다");
        }
        if (!receptionOpen || !isWaitingAndUnexpired(verifiedEntry, receivedAt)) {
            return false;
        }
        if (Duration.between(requestedAt, receivedAt).abs().compareTo(allowedSkew) > 0) {
            return false;
        }
        expiry = QueueExpiry.startingAt(receivedAt);
        return true;
    }

    public boolean expire(ActiveEntryRef expectedEntry, Instant now) {
        if (!matchesWaiting(expectedEntry) || !expiry.hasExpiredAt(now)) {
            return false;
        }
        clearCurrent();
        return true;
    }

    public boolean cancel(ActiveEntryRef expectedEntry) {
        if (!matchesWaiting(expectedEntry)) {
            return false;
        }
        clearCurrent();
        return true;
    }

    public boolean isCheckingOut() {
        return status == Status.CHECKING_OUT;
    }

    public boolean canBeginPreparation(ActiveEntryRef expectedEntry, Instant now) {
        return isWaitingAndUnexpired(expectedEntry, now);
    }

    public boolean beginPreparation(ActiveEntryRef expectedEntry, Instant now) {
        if (!canBeginPreparation(expectedEntry, now)) {
            return false;
        }
        status = Status.PREPARING;
        expiry = null;
        return true;
    }

    public boolean beginClosing(ActiveEntryRef expectedEntry) {
        if (status != Status.PREPARING || !matchesCurrent(expectedEntry)) {
            return false;
        }
        status = Status.CLOSING;
        return true;
    }

    public boolean recordConfirmed(ActiveEntryRef expectedEntry) {
        if ((status != Status.PREPARING && status != Status.CLOSING) || !matchesCurrent(expectedEntry)) {
            return false;
        }
        status = Status.CHECKING_OUT;
        return true;
    }

    public boolean recordClosed(ActiveEntryRef expectedEntry) {
        if (status != Status.CLOSING || !matchesCurrent(expectedEntry)) {
            return false;
        }
        clearCurrent();
        return true;
    }

    private enum Status {
        WAITING, PREPARING, CLOSING, CHECKING_OUT
    }

    public boolean finishCheckout(ActiveEntryRef expectedEntry) {
        if (!isCheckingOut() || !matchesCurrent(expectedEntry)) {
            return false;
        }
        clearCurrent();
        return true;
    }

    private boolean matchesCurrent(ActiveEntryRef expectedEntry) {
        return currentRef != null && currentRef.equals(expectedEntry);
    }

    private boolean matchesWaiting(ActiveEntryRef expectedEntry) {
        return status == Status.WAITING && matchesCurrent(expectedEntry);
    }

    private boolean isWaitingAndUnexpired(ActiveEntryRef expectedEntry, Instant now) {
        return matchesWaiting(expectedEntry) && !expiry.hasExpiredAt(now);
    }

    private void clearCurrent() {
        currentRef = null;
        expiry = null;
        status = Status.WAITING;
    }

    public enum Registration {
        ACCEPTED, REUSED, REJECTED
    }
}
