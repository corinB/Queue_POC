package com.example.ticketing.availability.reservation.application;

import com.example.ticketing.availability.reservation.domain.model.Reservation;
import com.example.ticketing.availability.admission.application.AdmittedEntry;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

public interface PurchaseRepository {
    Optional<Purchase> find(String reservationId);

    void initialize(AdmittedEntry entry);

    <T> T update(String reservationId, Function<Purchase, T> command);

    List<String> due(Instant now, String afterId, int limit);

    int pendingReturns(String screeningId);

    int pendingRedisReturns(String screeningId);

    final class Purchase {
        private final String buyerId;
        private final Reservation reservation;
        private PurchaseWork work;

        public Purchase(String buyerId, Reservation reservation, PurchaseWork work) {
            this.buyerId = buyerId;
            this.reservation = reservation;
            this.work = work;
        }

        public String buyerId() { return buyerId; }

        public Reservation reservation() { return reservation; }

        public PurchaseWork work() { return work; }

        public void work(PurchaseWork updated) { this.work = updated; }
    }
}
