package com.example.ticketing.availability.admission.domain.model;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

public final class AdmissionPreparation {
    private final Identity identity;
    private Status status;
    private Confirmation confirmation;

    private AdmissionPreparation(Identity identity, Status status, Confirmation confirmation) {
        this.identity = Objects.requireNonNull(identity);
        this.status = Objects.requireNonNull(status);
        if ((status == Status.ADMITTED) != (confirmation != null)) {
            throw new IllegalArgumentException("입장 확정 상태와 예매 근거가 일치해야 합니다");
        }
        this.confirmation = confirmation;
    }

    public static AdmissionPreparation prepare(Identity identity) {
        return new AdmissionPreparation(identity, Status.PREPARED, null);
    }

    public static AdmissionPreparation closed(Identity identity) {
        return new AdmissionPreparation(identity, Status.CLOSED, null);
    }

    public static AdmissionPreparation restore(Identity identity, Status status, Confirmation confirmation) {
        return new AdmissionPreparation(identity, status, confirmation);
    }

    public void requireIdentity(Identity requested) {
        if (!identity.equals(requested)) {
            throw new Conflict("같은 신청의 구매자 또는 회차가 다릅니다");
        }
    }

    public Confirmation confirm(Instant admittedAt, Instant now, Instant closesAt, String reservationId) {
        if (status == Status.ADMITTED) {
            requireConfirmedAt(admittedAt);
            return confirmation;
        }
        if (status == Status.CLOSED) {
            throw new Conflict("이미 예매 준비가 종료됐습니다");
        }
        if (!now.isBefore(closesAt) || !admittedAt.isBefore(closesAt)) {
            throw new Conflict("회차 마감 후에는 입장을 확정할 수 없습니다");
        }
        confirmation = new Confirmation(reservationId, admittedAt);
        status = Status.ADMITTED;
        return confirmation;
    }

    public void requireConfirmedAt(Instant admittedAt) {
        if (confirmation == null || !confirmation.admittedAt().equals(admittedAt)) {
            throw new Conflict("최초 입장 시각이 다릅니다");
        }
    }

    public void close() {
        if (status == Status.ADMITTED) {
            throw new AlreadyAdmitted(identity.entryId(), confirmation.reservationId());
        }
        status = Status.CLOSED;
    }

    public Identity identity() {
        return identity;
    }

    public Status status() {
        return status;
    }

    public Optional<Confirmation> confirmation() {
        return Optional.ofNullable(confirmation);
    }

    public record Identity(String entryId, String screeningId, String buyerId) {
        public Identity {
            if (entryId.isBlank() || screeningId.isBlank() || buyerId.isBlank()) {
                throw new IllegalArgumentException("신청·회차·구매자 식별자가 필요합니다");
            }
        }
    }

    public record Confirmation(String reservationId, Instant admittedAt) {
        public Confirmation {
            Objects.requireNonNull(reservationId);
            Objects.requireNonNull(admittedAt);
        }
    }

    public enum Status { PREPARED, ADMITTED, CLOSED }

    public static class Conflict extends RuntimeException {
        public Conflict(String message) {
            super(message);
        }
    }

    public static final class AlreadyAdmitted extends Conflict {
        private final String entryId;
        private final String reservationId;

        private AlreadyAdmitted(String entryId, String reservationId) {
            super("이미 입장이 확정됐습니다.");
            this.entryId = entryId;
            this.reservationId = reservationId;
        }

        public String entryId() {
            return entryId;
        }

        public String reservationId() {
            return reservationId;
        }
    }
}
