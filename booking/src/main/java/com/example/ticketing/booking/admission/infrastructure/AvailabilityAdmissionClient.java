package com.example.ticketing.booking.admission.infrastructure;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

import com.example.ticketing.booking.admission.application.AdmissionStore.Work;
import com.example.ticketing.booking.admission.application.AdmissionPreparationGateway;
import io.netty.channel.ChannelOption;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientException;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.client.HttpClientRequest;
import reactor.netty.http.client.HttpClientResponse;

@Component
public class AvailabilityAdmissionClient implements AdmissionPreparationGateway {

    private static final String PREPARATION = "/internal/v1/admission-preparations/{entryId}";
    private static final Observation UNKNOWN = new Observation(0, null);
    private final WebClient client;

    public AvailabilityAdmissionClient(
            WebClient.Builder builder,
            @Value("${ticket.availability.base-url}") String baseUrl,
            @Value("${ticket.availability.connect-timeout}") Duration connectTimeout,
            @Value("${ticket.availability.read-timeout}") Duration readTimeout) {
        var transport = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, Math.toIntExact(connectTimeout.toMillis()))
                .responseTimeout(readTimeout.isZero() ? null : readTimeout)
                .disableRetry(true)
                .followRedirect(AvailabilityAdmissionClient::isReadRedirect);
        this.client = builder.baseUrl(baseUrl).clientConnector(new ReactorClientHttpConnector(transport)).build();
    }

    private static boolean isReadRedirect(HttpClientRequest request, HttpClientResponse response) {
        if (!HttpMethod.GET.equals(request.method())) {
            return false;
        }
        String location = response.responseHeaders().get(HttpHeaderNames.LOCATION);
        if (location == null || location.isBlank()) {
            return false;
        }
        return switch (response.status().code()) {
            case 300, 301, 302, 303, 307 -> {
                URI source = URI.create(request.resourceUrl());
                yield source.getScheme().equalsIgnoreCase(source.resolve(location).getScheme());
            }
            default -> false;
        };
    }

    @Override
    public Mono<Observation> lookup(Work work) {
        return exchange(client.get().uri(PREPARATION, work.entryId()), work);
    }

    @Override
    public Mono<Observation> prepare(Work work) {
        return exchange(client.put().uri(PREPARATION, work.entryId())
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new PreparationInput(work.screeningId(), work.buyerId())), work);
    }

    @Override
    public Mono<Observation> confirm(Work work) {
        return exchange(client.put().uri(PREPARATION + "/confirmation", work.entryId())
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ConfirmationInput(work.screeningId(), work.buyerId(), work.admittedAt())), work);
    }

    @Override
    public Mono<Observation> close(Work work) {
        return exchange(client.delete().uri(builder -> builder.path(PREPARATION)
                .queryParam("screeningId", "{screeningId}")
                .queryParam("buyerId", "{buyerId}")
                .build(work.entryId(), work.screeningId(), work.buyerId()))
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_FORM_URLENCODED_VALUE), work);
    }

    @Override
    public Mono<Integer> abandon(Work work) {
        return client.post()
                .uri("/api/v1/reservations/{reservationId}/abandonment", work.reservationId())
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .header("X-Buyer-Id", work.buyerId())
                .header("Idempotency-Key", "queue-withdrawal-" + work.entryId())
                .exchangeToMono(response -> Mono.just(response.statusCode().value()))
                .onErrorReturn(WebClientException.class, 0);
    }

    private static Mono<Observation> exchange(WebClient.RequestHeadersSpec<?> request, Work work) {
        return request.exchangeToMono(response -> {
                    int status = response.statusCode().value();
                    if (status != 200) {
                        return Mono.just(new Observation(status, null));
                    }
                    return response.bodyToMono(Preparation.class)
                            .filter(state -> Objects.equals(state.entryId(), work.entryId())
                                    && Objects.equals(state.screeningId(), work.screeningId())
                                    && Objects.equals(state.buyerId(), work.buyerId()))
                            .map(state -> new Observation(status, state))
                            .defaultIfEmpty(UNKNOWN)
                            .onErrorReturn(UNKNOWN);
                })
                .onErrorReturn(WebClientException.class, UNKNOWN);
    }

    private record PreparationInput(String screeningId, String buyerId) {
    }

    private record ConfirmationInput(String screeningId, String buyerId, Instant admittedAt) {
    }
}
