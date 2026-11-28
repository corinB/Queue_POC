package com.example.ticketing.availability.schedule.domain.vo;

public record TotalAllocation(int value) {
    public TotalAllocation {
        if (value < 1) {
            throw new IllegalArgumentException("Total allocation must be at least one ticket");
        }
    }
}
