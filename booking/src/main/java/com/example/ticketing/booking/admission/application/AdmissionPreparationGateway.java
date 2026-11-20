package com.example.ticketing.booking.admission.application;

import java.time.Instant;
import com.example.ticketing.booking.admission.application.AdmissionStore.Work;

public interface AdmissionPreparationGateway {
    boolean ready(String screeningId);
    Observation lookup(Work work);
    Observation prepare(Work work);
    Observation confirm(Work work);
    Observation close(Work work);
    int abandon(Work work);

    record Observation(int httpStatus, Preparation preparation) {
        public boolean hasStatus(String expected) {
            return preparation != null && expected.equals(preparation.status());
        }
    }

    record Preparation(String entryId, String screeningId, String buyerId, String status,
                              String reservationId, Instant admittedAt, Instant purchaseDeadline) {
    }

}
