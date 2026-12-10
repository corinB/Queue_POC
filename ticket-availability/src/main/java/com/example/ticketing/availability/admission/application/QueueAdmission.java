package com.example.ticketing.availability.admission.application;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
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
    private final AdmissionEntryWindow<AdmissionOperations.EntryCandidate, AdmissionOperations.Result> entryWindow =
            new AdmissionEntryWindow<>();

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
        String screeningId = heartbeat.entry().screeningId();
        var candidate = new AdmissionOperations.EntryCandidate(entryId, buyerId, token, key, id(), id());
        if (heartbeat.windowEligible()) {
            return entryWindow.submit(screeningId, candidate, candidates -> admitBatch(screeningId, candidates),
                    () -> admit(screeningId, candidate));
        }
        return admit(screeningId, candidate);
    }

    private AdmissionOperations.Result admit(String screeningId, AdmissionOperations.EntryCandidate candidate) {
        var closesAt = operations.closesAt(screeningId);
        if (closesAt.isEmpty()) {
            return failure("UNAVAILABLE");
        }
        Instant admittedAt = clock.instant();
        return operations.admit(candidate.entryId(), candidate.buyerId(), candidate.token(), candidate.idempotencyKey(),
                candidate.reservationId(), candidate.orderId(), admittedAt, deadline(admittedAt, closesAt.get()));
    }

    private List<AdmissionOperations.Result> admitBatch(String screeningId,
                                                        List<AdmissionOperations.EntryCandidate> candidates) {
        var closesAt = operations.closesAt(screeningId);
        if (closesAt.isEmpty()) {
            return Collections.nCopies(candidates.size(), failure("UNAVAILABLE"));
        }
        Instant admittedAt = clock.instant();
        return operations.admitBatch(screeningId, candidates, admittedAt, deadline(admittedAt, closesAt.get()));
    }

    private static Instant deadline(Instant admittedAt, Instant closesAt) {
        return admittedAt.isBefore(closesAt) ? AdmissionTimes.purchaseDeadline(admittedAt, closesAt) : admittedAt;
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
