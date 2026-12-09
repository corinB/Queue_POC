package com.example.ticketing.availability.schedule.domain.repository;

import java.util.Optional;

import com.example.ticketing.availability.schedule.domain.model.Screening;
import com.example.ticketing.availability.schedule.domain.vo.ScreeningId;

public interface ScreeningRepository {
    Optional<Screening> find(ScreeningId screeningId);
}
