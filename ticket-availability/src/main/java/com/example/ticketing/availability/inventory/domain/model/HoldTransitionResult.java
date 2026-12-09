package com.example.ticketing.availability.inventory.domain.model;

public enum HoldTransitionResult {
    SOLD, RELEASED, RESTORED, ALREADY_SOLD, ALREADY_RELEASED, ALREADY_RESTORED, NOT_FOUND, CONFLICT
}
