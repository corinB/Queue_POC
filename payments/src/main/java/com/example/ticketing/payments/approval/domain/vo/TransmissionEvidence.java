package com.example.ticketing.payments.approval.domain.vo;

import java.time.Instant;
import java.util.Objects;

public record TransmissionEvidence(Status status, Instant sentAt) {
    public TransmissionEvidence {
        Objects.requireNonNull(status, "전송 여부는 필수입니다");
        if ((status == Status.SENT) != (sentAt != null)) {
            throw new IllegalArgumentException("실제 전송을 확인한 경우에만 전송 시각이 필요합니다");
        }
    }

    public static TransmissionEvidence sentAt(Instant sentAt) {
        return new TransmissionEvidence(Status.SENT, sentAt);
    }

    public static TransmissionEvidence notSent() {
        return new TransmissionEvidence(Status.NOT_SENT, null);
    }

    public static TransmissionEvidence unknown() {
        return new TransmissionEvidence(Status.UNKNOWN, null);
    }

    public enum Status {
        NOT_SENT, UNKNOWN, SENT
    }
}
