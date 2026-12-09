package com.example.ticketing.availability.admission.domain.model;

import com.example.ticketing.availability.admission.domain.vo.ActiveEntryRef;
import com.example.ticketing.availability.admission.domain.vo.QueueExpiry;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

public final class ActiveEntry {
    private final String buyerId;
    private ActiveEntryRef currentRef;
    private QueueExpiry expiry;
    private boolean checkingOut;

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
        return checkingOut;
    }

    public boolean canEnterCheckout(ActiveEntryRef expectedEntry, Instant now) {
        return isWaitingAndUnexpired(expectedEntry, now);
    }

    public boolean enterCheckout(ActiveEntryRef expectedEntry, Instant now) {
        if (!canEnterCheckout(expectedEntry, now)) {
            return false;
        }
        checkingOut = true;
        expiry = null;
        return true;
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
        return !isCheckingOut() && matchesCurrent(expectedEntry);
    }

    private boolean isWaitingAndUnexpired(ActiveEntryRef expectedEntry, Instant now) {
        return matchesWaiting(expectedEntry) && !expiry.hasExpiredAt(now);
    }

    private void clearCurrent() {
        currentRef = null;
        expiry = null;
        checkingOut = false;
    }

    public enum Registration {
        ACCEPTED, REUSED, REJECTED
    }
}
