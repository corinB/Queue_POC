package com.example.ticketing.availability.admission.domain.model;

import com.example.ticketing.availability.admission.domain.vo.CheckoutCapacity;
import com.example.ticketing.availability.admission.domain.vo.QueueNumber;
import com.example.ticketing.availability.admission.domain.vo.QueuePosition;
import com.example.ticketing.availability.admission.domain.vo.WaitingLimit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdmissionQueueTest {
    @Test
    @DisplayName("대기번호는 반납 뒤에도 증가하고 현재 순번은 앞에 남은 인원으로 계산한다")
    void issuesIncreasingNumbersAndUpdatesPositionAfterReturn() {
        AdmissionQueue queue = new AdmissionQueue("screening-1", new CheckoutCapacity(1));
        WaitingLimit waitingLimit = new WaitingLimit(2);

        QueueEntry first = queue.enqueue("A", true, true, 0, waitingLimit).orElseThrow();
        QueueEntry second = queue.enqueue("B", true, true, 1, waitingLimit).orElseThrow();

        assertEquals(new QueueNumber(1), first.number());
        assertEquals(new QueueNumber(2), second.number());
        assertEquals("B", second.entryId());
        assertEquals(Optional.of(new QueuePosition(2)), queue.positionOf(second, 1));

        queue.returnEntry(first);

        assertFalse(first.isWaiting());
        assertTrue(queue.positionOf(first, 0).isEmpty());
        assertEquals(new QueueNumber(2), second.number());
        assertEquals(Optional.of(new QueuePosition(1)), queue.positionOf(second, 0));

        queue.returnEntry(second);
        QueueEntry third = queue.enqueue("C", true, true, 0, waitingLimit).orElseThrow();

        assertFalse(second.isWaiting());
        assertEquals(new QueueNumber(3), third.number());
        assertEquals(new CheckoutCapacity(1), queue.checkoutCapacity());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("closedQueueCases")
    @DisplayName("접수를 거절하면 현재 신청과 다음 발급번호가 보존된다")
    void rejectsWithoutChangingExistingEntryOrConsumingNumber(
            String reason, boolean ready, boolean receptionOpen, int waitingLimit) {
        AdmissionQueue queue = new AdmissionQueue("screening-1", new CheckoutCapacity(1));
        QueueEntry first = queue.enqueue("A", true, true, 0, new WaitingLimit(2)).orElseThrow();

        assertTrue(queue.enqueue("B", ready, receptionOpen, 1, new WaitingLimit(waitingLimit)).isEmpty());

        assertTrue(first.isWaiting());
        assertEquals(new QueueNumber(1), first.number());
        QueueEntry next = queue.enqueue("C", true, true, 1, new WaitingLimit(2)).orElseThrow();
        assertEquals(new QueueNumber(2), next.number());
    }

    private static Stream<Arguments> closedQueueCases() {
        return Stream.of(
                Arguments.of("회차 준비 미완료", false, true, 2),
                Arguments.of("접수 마감", true, false, 2),
                Arguments.of("대기 한도 도달", true, true, 1)
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("zeroValues")
    @DisplayName("정원과 대기 한도, 번호와 순번은 0을 허용하지 않는다")
    void rejectsZero(String valueName, Executable creation) {
        assertThrows(IllegalArgumentException.class, creation);
    }

    private static Stream<Arguments> zeroValues() {
        return Stream.of(
                Arguments.of("결제 정원", (Executable) () -> new CheckoutCapacity(0)),
                Arguments.of("대기 한도", (Executable) () -> new WaitingLimit(0)),
                Arguments.of("대기번호", (Executable) () -> new QueueNumber(0)),
                Arguments.of("현재 순번", (Executable) () -> new QueuePosition(0))
        );
    }
}
