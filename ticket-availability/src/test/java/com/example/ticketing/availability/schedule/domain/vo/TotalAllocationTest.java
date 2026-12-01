package com.example.ticketing.availability.schedule.domain.vo;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("최초 총 판매 수량")
class TotalAllocationTest {
    @ParameterizedTest
    @ValueSource(ints = {1, 100})
    @DisplayName("한 장과 개인 구매 상한을 넘는 회차 총량을 허용한다")
    void acceptsPositiveAllocation(int value) {
        assertEquals(value, new TotalAllocation(value).value());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    @DisplayName("총량이 0 이하이면 거절한다")
    void rejectsNonpositiveAllocation(int value) {
        assertThrows(IllegalArgumentException.class, () -> new TotalAllocation(value));
    }
}
