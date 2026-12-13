package com.example.ticketing.booking.admission.application;

import java.time.Instant;
import com.example.ticketing.booking.admission.application.AdmissionStore.Work;
import reactor.core.publisher.Mono;

public interface AdmissionPreparationGateway {
    Mono<Observation> lookup(Work work);
    Mono<Observation> prepare(Work work);
    Mono<Observation> confirm(Work work);
    Mono<Observation> close(Work work);
    Mono<Integer> abandon(Work work);

    record Observation(int httpStatus, Preparation preparation) {
        public boolean hasStatus(String expected) {
            return preparation != null && expected.equals(preparation.status());
        }
    }

    record Preparation(String entryId, String screeningId, String buyerId, String status,
                              String reservationId, Instant admittedAt, Instant purchaseDeadline) {
    }

}
