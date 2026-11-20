package com.example.ticketing.availability.reservation.application;

import java.time.Instant;
import java.util.List;

public interface CheckoutReleaseWorkStore {
    void record(CheckoutReleaseWork work);

    List<CheckoutReleaseWork> pending(CheckoutReleaseWork after, int limit);

    void markRegistered(CheckoutReleaseWork work, Instant registeredAt);
}
