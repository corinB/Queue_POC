package com.example.ticketing.availability.schedule.infrastructure;

import java.time.Instant;

import com.example.ticketing.availability.schedule.domain.model.Screening;
import com.example.ticketing.availability.schedule.domain.vo.ScreeningId;
import com.example.ticketing.availability.schedule.domain.vo.ScreeningTimes;
import com.example.ticketing.availability.schedule.domain.vo.TotalAllocation;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "screening")
class ScreeningRow {
    @Id
    @Column(name = "screening_id")
    private String id;

    @Column(name = "opens_at", nullable = false)
    private Instant opensAt;

    @Column(name = "closes_at", nullable = false)
    private Instant closesAt;

    @Column(name = "starts_at", nullable = false)
    private Instant startsAt;

    @Column(name = "total_quantity", nullable = false)
    private int totalQuantity;

    @Column(name = "registered_at", nullable = false)
    private Instant registeredAt;

    protected ScreeningRow() {
    }

    Screening toDomain() {
        return Screening.register(new ScreeningId(id), new ScreeningTimes(opensAt, closesAt, startsAt),
                new TotalAllocation(totalQuantity), registeredAt);
    }
}
