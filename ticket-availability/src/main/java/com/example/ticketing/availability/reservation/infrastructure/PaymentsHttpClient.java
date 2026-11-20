package com.example.ticketing.availability.reservation.infrastructure;

import com.example.ticketing.availability.reservation.application.PurchaseFailure;
import com.example.ticketing.availability.reservation.application.PurchasePayments;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Optional;

@Component
class PaymentsHttpClient implements PurchasePayments {
    private static final String WORK_PATH = "/internal/v1/payments/{orderId}/{operation}/{workId}";

    private final RestClient client;
    private final CircuitBreaker mutations = newBreaker("payments-mutation");
    private final CircuitBreaker reads = newBreaker("payments-lookup");
    private final Retry lookupRetry = Retry.of("payments-lookup", RetryConfig.custom()
            .maxAttempts(2).waitDuration(Duration.ofMillis(100))
            .retryOnException(failure -> !Thread.currentThread().isInterrupted() && transportFailure(failure)).build());

    PaymentsHttpClient(@Value("${ticketing.payments.base-url}") URI baseUrl, JsonMapper json) {
        HttpClient transport = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500)).build();
        var factory = new JdkClientHttpRequestFactory(transport);
        factory.setReadTimeout(Duration.ofSeconds(2));
        this.client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory)
                .configureMessageConverters(converters -> converters.withJsonConverter(new JacksonJsonHttpMessageConverter(json)))
                .build();
    }

    @Override
    public void submitApproval(String orderId, String attemptId, ApprovalInput input) {
        submit(orderId, "approval-attempts", attemptId, input);
    }

    @Override
    public Optional<ApprovalResult> submitAndReadApproval(String orderId, String attemptId, ApprovalInput input) {
        try {
            var response = mutations.executeSupplier(() -> client.put()
                    .uri(WORK_PATH, orderId, "approval-attempts", attemptId)
                    .contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON).body(input)
                    .retrieve().toEntity(ApprovalResult.class));
            if (response.getStatusCode().value() == 202) {
                return Optional.empty();
            }
            if (response.getStatusCode().value() != 200 || response.getBody() == null) {
                throw PurchaseFailure.unavailable();
            }
            var result = response.getBody();
            return switch (result.status()) {
                case "APPROVED", "DECLINED", "NOT_SENT" -> Optional.of(result);
                default -> Optional.empty();
            };
        } catch (RestClientException | CallNotPermittedException failure) {
            throw PurchaseFailure.unavailable();
        }
    }

    @Override
    public Optional<ApprovalResult> approval(String orderId, String attemptId) {
        return lookup(orderId, "approval-attempts", attemptId, ApprovalResult.class);
    }

    @Override
    public void submitRefund(String orderId, String refundId, RefundInput input) {
        submit(orderId, "refunds", refundId, input);
    }

    @Override
    public Optional<RefundResult> refund(String orderId, String refundId) {
        return lookup(orderId, "refunds", refundId, RefundResult.class);
    }

    private void submit(String orderId, String operation, String workId, Object input) {
        try {
            int status = mutations.executeSupplier(() -> client.put().uri(WORK_PATH, orderId, operation, workId)
                    .contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON).body(input)
                    .retrieve().toBodilessEntity().getStatusCode().value());
            if (status != 200 && status != 202) {
                throw PurchaseFailure.unavailable();
            }
        } catch (RestClientException | CallNotPermittedException failure) {
            throw PurchaseFailure.unavailable();
        }
    }

    private <T> Optional<T> lookup(String orderId, String operation, String workId, Class<T> type) {
        try {
            return reads.executeSupplier(() -> lookupRetry.executeSupplier(() -> read(orderId, operation, workId, type)));
        } catch (RestClientException | CallNotPermittedException failure) {
            throw PurchaseFailure.unavailable();
        }
    }

    private <T> Optional<T> read(String orderId, String operation, String workId, Class<T> type) {
        try {
            var response = client.get().uri(WORK_PATH, orderId, operation, workId).accept(MediaType.APPLICATION_JSON)
                    .retrieve().toEntity(type);
            if (response.getStatusCode().value() != 200 || response.getBody() == null) {
                throw PurchaseFailure.unavailable();
            }
            return Optional.of(response.getBody());
        } catch (HttpClientErrorException.NotFound missing) {
            return Optional.empty();
        }
    }

    private static CircuitBreaker newBreaker(String name) {
        return CircuitBreaker.of(name, CircuitBreakerConfig.custom().slidingWindowSize(10).minimumNumberOfCalls(5)
                .failureRateThreshold(50).waitDurationInOpenState(Duration.ofSeconds(5))
                .permittedNumberOfCallsInHalfOpenState(1).recordException(PaymentsHttpClient::transportFailure).build());
    }

    private static boolean transportFailure(Throwable failure) {
        return failure instanceof ResourceAccessException || failure instanceof HttpServerErrorException;
    }
}
