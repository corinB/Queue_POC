package com.example.ticketing.availability.admission.application;

import com.example.ticketing.availability.admission.domain.model.AdmissionPreparation;

import java.time.Instant;
import java.util.Optional;

public interface AdmissionPreparationStore {
    Optional<Stored> find(String entryId);

    Optional<Stored> lock(String entryId);

    void insertIfAbsent(AdmissionPreparation preparation, Instant observedAt);

    void save(Stored state);

    record Stored(AdmissionPreparation preparation, Instant observedAt, Instant purchaseDeadline) {
    }
}
