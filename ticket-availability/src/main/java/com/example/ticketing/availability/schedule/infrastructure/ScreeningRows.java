package com.example.ticketing.availability.schedule.infrastructure;

import java.util.Optional;

import org.springframework.data.repository.Repository;

interface ScreeningRows extends Repository<ScreeningRow, String> {
    Optional<ScreeningRow> findById(String id);
}
