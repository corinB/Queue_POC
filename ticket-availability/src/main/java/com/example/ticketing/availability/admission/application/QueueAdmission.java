package com.example.ticketing.availability.admission.application;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import com.example.ticketing.availability.admission.domain.vo.QueueExpiry;
import com.example.ticketing.availability.schedule.application.ScreeningRegistrationStore;
import com.example.ticketing.availability.schedule.domain.repository.ScreeningRepository;
import com.example.ticketing.availability.schedule.domain.vo.ScreeningId;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class QueueAdmission {
    private final AdmissionOperations operations;
    private final ScreeningRepository screenings;
    private final ScreeningRegistrationStore opening;
    private final AdmittedEntryReader entries;
    private final ObjectProvider<AdmittedEntryWithdrawal> withdrawal;
    private final Duration requestTolerance;
    private final Clock clock;

    public QueueAdmission(AdmissionOperations operations, ScreeningRepository screenings,
                          ScreeningRegistrationStore opening, AdmittedEntryReader entries,
                          ObjectProvider<AdmittedEntryWithdrawal> withdrawal, Clock clock,
                          @Value("${ticketing.admission.request-tolerance:5s}") Duration requestTolerance) {
        this.operations = operations;
        this.screenings = screenings;
        this.opening = opening;
        this.entries = entries;
        this.withdrawal = withdrawal;
        this.requestTolerance = requestTolerance;
        this.clock = clock;
    }

    public AdmissionOperations.Result join(String screeningId, String buyerId, String key) {
        var screening = screenings.find(new ScreeningId(screeningId));
        if (screening.isEmpty()) {
            return failure("NOT_FOUND");
        }
        if (!opening.wasOpened(screeningId)) {
            return failure("UNAVAILABLE");
        }
        Instant now = clock.instant();
        return operations.join(id(), id(), buyerId, screeningId, key, now, QueueExpiry.startingAt(now).value());
    }

    public AdmissionOperations.Result get(String entryId, String buyerId, String token) {
        return operations.get(entryId, buyerId, token, clock.instant());
    }

    public AdmissionOperations.Result poll(String entryId, String buyerId, String token, String key,
                                           Instant requestedAt) {
        Instant receivedAt = clock.instant();
        boolean validTime = AdmissionTimes.validRequestTime(requestedAt, receivedAt, requestTolerance);
        Instant renewalExpiry = validTime ? QueueExpiry.startingAt(receivedAt).value() : null;
        var heartbeat = operations.heartbeat(entryId, buyerId, token, key, requestedAt, receivedAt, renewalExpiry);
        if (!"HEARTBEAT".equals(heartbeat.code())) {
            return heartbeat;
        }
        var closesAt = operations.closesAt(heartbeat.entry().screeningId());
        if (closesAt.isEmpty()) {
            return failure("UNAVAILABLE");
        }
        Instant admittedAt = clock.instant();
        Instant deadline = admittedAt.isBefore(closesAt.get())
                ? AdmissionTimes.purchaseDeadline(admittedAt, closesAt.get()) : admittedAt;
        return operations.admit(entryId, buyerId, token, key, id(), id(), admittedAt, deadline);
    }

    public AdmissionOperations.Result withdraw(String entryId, String buyerId, String token) {
        var result = operations.withdraw(entryId, buyerId, token, clock.instant());
        if (!"ABANDON".equals(result.code())) {
            return result;
        }
        var entry = entries.findAdmittedEntry(result.entry().reservationId());
        if (entry.isEmpty()) {
            return failure("UNAVAILABLE");
        }
        var command = withdrawal.getIfAvailable();
        if (command == null || !command.abandon(entry.get())) {
            return new AdmissionOperations.Result("PENDING", result.entry(), null);
        }
        return get(entryId, buyerId, token);
    }

    private static AdmissionOperations.Result failure(String code) {
        return new AdmissionOperations.Result(code, null, null);
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
