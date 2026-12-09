package com.example.ticketing.availability.admission.application;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface AdmittedEntryReader {
    Optional<AdmittedEntry> findAdmittedEntry(String reservationId);

    default List<AdmittedEntry> findExpired(Instant now, int limit) {
        return findExpired(now, 0, limit);
    }

    List<AdmittedEntry> findExpired(Instant now, int offset, int limit);
}
