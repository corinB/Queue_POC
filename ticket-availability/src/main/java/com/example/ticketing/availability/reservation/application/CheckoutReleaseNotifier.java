package com.example.ticketing.availability.reservation.application;

public interface CheckoutReleaseNotifier {
    void notifyReady(CheckoutReleaseWork work);
}
