package com.example.ticketing.availability.admission.application;

public interface AdmissionCheckoutSettlement {
    boolean finish(String entryId, String buyerId, String screeningId);
}
