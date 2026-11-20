package com.example.ticketing.booking.admission.domain.model;

import com.example.ticketing.booking.admission.domain.vo.CheckoutCapacity;
import com.example.ticketing.booking.admission.domain.vo.QueueNumber;
import com.example.ticketing.booking.admission.domain.vo.QueuePosition;
import com.example.ticketing.booking.admission.domain.vo.WaitingLimit;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

public final class AdmissionQueue {
    private static final QueuePosition FIRST_POSITION = new QueuePosition(1);

    private final String screeningId;
    private final CheckoutCapacity checkoutCapacity;
    private long lastIssuedNumber;
    private int checkoutCount;

    public AdmissionQueue(String screeningId, CheckoutCapacity checkoutCapacity) {
        Objects.requireNonNull(screeningId, "회차 ID는 필수입니다");
        if (screeningId.isBlank()) {
            throw new IllegalArgumentException("회차 ID는 비어 있거나 공백일 수 없습니다");
        }

        this.screeningId = screeningId;
        this.checkoutCapacity = Objects.requireNonNull(checkoutCapacity, "동시 결제 정원은 필수입니다");
    }

    public String screeningId() {
        return screeningId;
    }

    public CheckoutCapacity checkoutCapacity() {
        return checkoutCapacity;
    }

    public Optional<QueueEntry> enqueue(
            String entryId, boolean screeningReady, boolean receptionOpen, int waitingCount,
            WaitingLimit waitingLimit) {
        Objects.requireNonNull(waitingLimit, "대기 한도는 필수입니다");
        if (waitingCount < 0) {
            throw new IllegalArgumentException("대기 인원은 0명 이상이어야 합니다");
        }
        if (!screeningReady || !receptionOpen || waitingCount >= waitingLimit.value()) {
            return Optional.empty();
        }

        QueueNumber number = new QueueNumber(Math.incrementExact(lastIssuedNumber));
        QueueEntry entry = new QueueEntry(screeningId, entryId, number);
        lastIssuedNumber = number.value();
        return Optional.of(entry);
    }

    public Optional<QueuePosition> positionOf(QueueEntry entry, int waitingAhead) {
        requireEntryFromThisScreening(entry);
        if (!entry.isWaiting()) {
            return Optional.empty();
        }
        if (waitingAhead < 0) {
            throw new IllegalArgumentException("앞의 대기 인원은 0명 이상이어야 합니다");
        }
        return Optional.of(new QueuePosition(Math.incrementExact(waitingAhead)));
    }

    public void returnEntry(QueueEntry entry) {
        requireEntryFromThisScreening(entry);
        entry.markReturned();
    }

    public int checkoutCount() {
        return checkoutCount;
    }

    public boolean beginPreparation(QueueEntry entry, int waitingAhead, boolean receptionOpen, boolean entryValid) {
        Optional<QueuePosition> position = positionOf(entry, waitingAhead);
        if (position.filter(FIRST_POSITION::equals).isEmpty() || !receptionOpen || !entryValid
                || checkoutCount >= checkoutCapacity.value()) {
            return false;
        }

        entry.markPreparing();
        checkoutCount++;
        return true;
    }

    public boolean beginClosing(QueueEntry entry) {
        requireEntryFromThisScreening(entry);
        if (!entry.isPreparing()) {
            return false;
        }
        entry.markClosing();
        return true;
    }

    public Optional<Instant> authorizeConfirmation(QueueEntry entry, Instant now, Instant closesAt) {
        requireEntryFromThisScreening(entry);
        if (!entry.isPreparing() || !now.isBefore(closesAt)) {
            return Optional.empty();
        }
        return Optional.of(entry.authorizeAdmission(now));
    }

    public boolean recordConfirmed(QueueEntry entry, Instant admittedAt) {
        requireEntryFromThisScreening(entry);
        if ((!entry.isPreparing() && !entry.isClosing()) || !entry.matchesAuthorization(admittedAt)) {
            return false;
        }
        entry.markAdmitted();
        return true;
    }

    public boolean recordClosed(QueueEntry entry) {
        requireEntryFromThisScreening(entry);
        if (!entry.isClosing()) {
            return false;
        }
        entry.markCheckoutFinished();
        checkoutCount--;
        return true;
    }

    public boolean finishCheckout(QueueEntry entry) {
        requireEntryFromThisScreening(entry);
        if (checkoutCount == 0 || !entry.isCheckingOut()) {
            return false;
        }

        entry.markCheckoutFinished();
        checkoutCount--;
        return true;
    }

    private void requireEntryFromThisScreening(QueueEntry entry) {
        Objects.requireNonNull(entry, "대기 신청은 필수입니다");
        if (!screeningId.equals(entry.screeningId())) {
            throw new IllegalArgumentException("대기 신청의 회차가 일치해야 합니다");
        }
    }
}
