package com.example.ticketing.availability.admission.presentation;

import com.example.ticketing.availability.admission.application.AdmissionPreparationStore.Stored;
import com.example.ticketing.availability.admission.application.SplitAdmissionPreparations;
import com.example.ticketing.availability.admission.domain.model.AdmissionPreparation;
import com.example.ticketing.availability.admission.domain.model.AdmissionPreparation.Identity;
import com.example.ticketing.availability.admission.domain.model.AdmissionPreparation.Status;
import com.example.ticketing.availability.schedule.application.ScreeningRegistrationStore;
import com.example.ticketing.availability.schedule.application.ScreeningRuntime;
import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;

@RestController
@RequiredArgsConstructor
@ConditionalOnProperty(name = "ticketing.admission.mode", havingValue = "split")
public class SplitAdmissionController {
    private static final String PREPARATION = "/internal/v1/admission-preparations/{entryId}";
    private final SplitAdmissionPreparations admissions;
    private final ScreeningRegistrationStore opening;
    private final ScreeningRuntime runtime;
    private final Clock clock;

    @GetMapping("/internal/v1/screenings/{screeningId}/readiness")
    public Readiness readiness(@PathVariable String screeningId) {
        var times = admissions.screening(screeningId).times();
        boolean ready = opening.wasOpened(screeningId) && runtime.ready(screeningId);
        return new Readiness(screeningId, times.opensAt(), times.closesAt(), times.startsAt(),
                ready ? "READY" : "PREPARING", clock.instant());
    }

    @PutMapping(PREPARATION)
    public Preparation prepare(@PathVariable String entryId, @Valid @RequestBody PreparationInput input) {
        return view(admissions.prepare(new Identity(entryId, input.screeningId(), input.buyerId())));
    }

    @GetMapping(PREPARATION)
    public Preparation get(@PathVariable String entryId) {
        return view(admissions.get(entryId));
    }

    @PutMapping(PREPARATION + "/confirmation")
    public Preparation confirm(@PathVariable String entryId, @Valid @RequestBody ConfirmationInput input) {
        return view(admissions.confirm(new Identity(entryId, input.screeningId(), input.buyerId()), input.admittedAt()));
    }

    @DeleteMapping(PREPARATION)
    public Preparation close(@PathVariable String entryId, @RequestParam String screeningId,
                             @RequestParam String buyerId) {
        return view(admissions.close(new Identity(entryId, screeningId, buyerId)));
    }

    @ExceptionHandler(AdmissionPreparation.AlreadyAdmitted.class)
    ResponseEntity<?> alreadyAdmitted(AdmissionPreparation.AlreadyAdmitted conflict) {
        return ResponseEntity.status(409).body(Map.of("code", "ADMISSION_ALREADY_CONFIRMED",
                "message", conflict.getMessage(), "details",
                Map.of("entryId", conflict.entryId(), "reservationId", conflict.reservationId())));
    }

    @ExceptionHandler(AdmissionPreparation.Conflict.class)
    ResponseEntity<?> conflict(AdmissionPreparation.Conflict conflict) {
        return problem(409, "STATE_CONFLICT", conflict.getMessage());
    }

    @ExceptionHandler(SplitAdmissionPreparations.NotFound.class)
    ResponseEntity<?> missing() {
        return problem(404, "NOT_FOUND", "회차 또는 신청별 예매 준비를 찾을 수 없습니다");
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentNotValidException.class,
            MissingServletRequestParameterException.class, IllegalArgumentException.class})
    ResponseEntity<?> invalid() {
        return problem(400, "INVALID_REQUEST", "요청 입력을 확인해 주세요");
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ResponseEntity<?> unavailable() {
        return problem(503, "UNAVAILABLE", "예매 준비의 현재 결과를 확인할 수 없습니다");
    }

    private static ResponseEntity<?> problem(int status, String code, String message) {
        return ResponseEntity.status(status).body(Map.of("code", code, "message", message));
    }

    private static Preparation view(Stored state) {
        var preparation = state.preparation();
        var identity = preparation.identity();
        var confirmed = preparation.confirmation().orElse(null);
        return new Preparation(identity.entryId(), identity.screeningId(), identity.buyerId(), preparation.status(),
                state.observedAt(), confirmed == null ? null : confirmed.reservationId(),
                confirmed == null ? null : confirmed.admittedAt(), state.purchaseDeadline());
    }

    public record PreparationInput(@NotBlank String screeningId, @NotBlank String buyerId) {
    }

    public record ConfirmationInput(@NotBlank String screeningId, @NotBlank String buyerId,
                                    @NotNull Instant admittedAt) {
    }

    public record Readiness(String screeningId, Instant opensAt, Instant closesAt, Instant startsAt, String status,
                            Instant observedAt) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Preparation(String entryId, String screeningId, String buyerId, Status status, Instant observedAt,
                              String reservationId, Instant admittedAt, Instant purchaseDeadline) {
    }
}
