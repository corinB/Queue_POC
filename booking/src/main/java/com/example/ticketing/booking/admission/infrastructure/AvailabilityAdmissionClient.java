package com.example.ticketing.booking.admission.infrastructure;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import com.example.ticketing.booking.admission.application.AdmissionStore.Work;
import com.example.ticketing.booking.admission.application.AdmissionPreparationGateway;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

@Component
public class AvailabilityAdmissionClient implements AdmissionPreparationGateway {

    private static final String PREPARATION = "/internal/v1/admission-preparations/{entryId}";
    private final RestClient client;

    public AvailabilityAdmissionClient(
            @Value("${ticket.availability.base-url}") String baseUrl,
            @Value("${ticket.availability.connect-timeout}") Duration connectTimeout,
            @Value("${ticket.availability.read-timeout}") Duration readTimeout) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectTimeout);
        factory.setReadTimeout(readTimeout);
        this.client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    public boolean ready(String screeningId) {
        try {
            return readReadiness(screeningId);
        } catch (ResourceAccessException firstFailure) {
            try {
                return readReadiness(screeningId);
            } catch (RestClientException secondFailure) {
                return false;
            }
        } catch (RestClientException failure) {
            return false;
        }
    }

    private boolean readReadiness(String screeningId) {
        return Boolean.TRUE.equals(client.get()
                .uri("/internal/v1/screenings/{screeningId}/readiness", screeningId)
                .exchange((request, response) -> {
                    if (response.getStatusCode().value() != 200) {
                        return false;
                    }
                    Readiness result = response.bodyTo(Readiness.class);
                    return result != null && screeningId.equals(result.screeningId())
                            && "READY".equals(result.status());
                }));
    }

    public Observation lookup(Work work) {
        return exchange(client.get().uri(PREPARATION, work.entryId()), work);
    }

    public Observation prepare(Work work) {
        return exchange(client.put().uri(PREPARATION, work.entryId())
                .contentType(MediaType.APPLICATION_JSON)
                .body(new PreparationInput(work.screeningId(), work.buyerId())), work);
    }

    public Observation confirm(Work work) {
        return exchange(client.put().uri(PREPARATION + "/confirmation", work.entryId())
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ConfirmationInput(work.screeningId(), work.buyerId(), work.admittedAt())), work);
    }

    public Observation close(Work work) {
        return exchange(client.delete().uri(builder -> builder.path(PREPARATION)
                .queryParam("screeningId", "{screeningId}")
                .queryParam("buyerId", "{buyerId}")
                .build(work.entryId(), work.screeningId(), work.buyerId())), work);
    }

    public int abandon(Work work) {
        try {
            return client.post()
                    .uri("/api/v1/reservations/{reservationId}/abandonment", work.reservationId())
                    .header("X-Buyer-Id", work.buyerId())
                    .header("Idempotency-Key", "queue-withdrawal-" + work.entryId())
                    .exchange((request, response) -> response.getStatusCode().value());
        } catch (RestClientException failure) {
            return 0;
        }
    }

    private static Observation exchange(RestClient.RequestHeadersSpec<?> request, Work work) {
        try {
            return request.exchange((sent, response) -> {
                int status = response.getStatusCode().value();
                if (status != 200) {
                    return new Observation(status, null);
                }
                Preparation state = response.bodyTo(Preparation.class);
                if (state == null || !Objects.equals(state.entryId(), work.entryId())
                        || !Objects.equals(state.screeningId(), work.screeningId())
                        || !Objects.equals(state.buyerId(), work.buyerId())) {
                    return new Observation(0, null);
                }
                return new Observation(status, state);
            });
        } catch (RestClientException failure) {
            return new Observation(0, null);
        }
    }

    private record Readiness(String screeningId, String status) {
    }

    private record PreparationInput(String screeningId, String buyerId) {
    }

    private record ConfirmationInput(String screeningId, String buyerId, Instant admittedAt) {
    }
}
