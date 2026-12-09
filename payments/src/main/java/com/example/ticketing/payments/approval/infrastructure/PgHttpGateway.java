package com.example.ticketing.payments.approval.infrastructure;

import com.example.ticketing.payments.approval.application.PgGateway;
import com.example.ticketing.payments.approval.domain.vo.ApprovalTransaction;
import com.example.ticketing.payments.approval.domain.vo.ReconciliationResult;
import com.example.ticketing.payments.approval.domain.vo.RefundTransaction;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

@Slf4j
public final class PgHttpGateway implements PgGateway {
    private final URI baseUri;
    private final Clock clock;
    private final ObjectMapper mapper;
    private final HttpClient client;
    private final RestClient lookupClient;
    private final Duration callTimeout;
    private final CircuitBreaker mutations;
    private final CircuitBreaker lookups;

    public PgHttpGateway(URI baseUri, Clock clock, ObjectMapper mapper, Duration connectTimeout, Duration callTimeout,
                         CircuitBreaker mutations, CircuitBreaker lookups) {
        this.baseUri = baseUri;
        this.clock = clock;
        this.mapper = mapper;
        this.callTimeout = callTimeout;
        this.mutations = mutations;
        this.lookups = lookups;
        client = HttpClient.newBuilder().connectTimeout(connectTimeout).version(HttpClient.Version.HTTP_1_1).build();
        var lookupFactory = new JdkClientHttpRequestFactory(client);
        lookupFactory.setReadTimeout(callTimeout);
        lookupClient = RestClient.builder().requestFactory(lookupFactory).build();
    }

    @Override
    public Reply<Authentication> authentication(String pgPaymentKey) {
        return lookup(uri(pgPaymentKey), Authentication.class,
                auth -> pgPaymentKey.equals(auth.pgPaymentKey()) && auth.orderId() != null
                        && auth.amountInWon() > 0 && auth.authenticatedAt() != null);
    }

    @Override
    public Reply<Decision> sendApproval(ApprovalTransaction transaction, Instant firstSendDeadline, DispatchWitness witness) {
        return approval(transaction, new ApprovalInput(transaction.orderId(), transaction.amountInWon()), firstSendDeadline, witness);
    }

    @Override
    public Reply<Decision> approval(ApprovalTransaction transaction) {
        return approval(transaction, null, null, null);
    }

    private Reply<Decision> approval(ApprovalTransaction transaction, ApprovalInput input, Instant deadline, DispatchWitness witness) {
        URI uri = uri(transaction.pgPaymentKey(), "approvals", transaction.approvalKey());
        Reply<ApprovalResponse> reply = exchange(uri, input, deadline, witness, ApprovalResponse.class,
                response -> transaction.equals(new ApprovalTransaction(response.orderId(), response.pgPaymentKey(),
                        response.approvalKey(), response.amountInWon())) && isDecision(response.status(), response.decidedAt()));
        return decision(reply, reply.value() == null ? null : new Decision(reply.value().status(), reply.value().decidedAt()));
    }

    @Override
    public Reply<Decision> sendRefund(RefundTransaction transaction, String approvalKey, DispatchWitness witness) {
        return refund(transaction, approvalKey, new RefundInput(transaction.orderId(), approvalKey, transaction.amountInWon()), witness);
    }

    @Override
    public Reply<Decision> refund(RefundTransaction transaction, String approvalKey) {
        return refund(transaction, approvalKey, null, null);
    }

    private Reply<Decision> refund(RefundTransaction transaction, String approvalKey, RefundInput input, DispatchWitness witness) {
        URI uri = uri(transaction.pgPaymentKey(), "refunds", transaction.refundId());
        Reply<RefundResponse> reply = exchange(uri, input, null, witness, RefundResponse.class,
                response -> approvalKey.equals(response.approvalKey()) && transaction.equals(new RefundTransaction(
                        response.orderId(), response.pgPaymentKey(), response.refundId(), response.amountInWon()))
                        && isDecision(response.status(), response.decidedAt()));
        return decision(reply, reply.value() == null ? null : new Decision(reply.value().status(), reply.value().decidedAt()));
    }

    private <T> Reply<T> exchange(URI uri, Object input, Instant deadline, DispatchWitness witness,
                                  Class<T> responseType, Predicate<T> matches) {
        if (input == null) {
            return lookup(uri, responseType, matches);
        }
        if (afterDeadline(deadline) || !mutations.tryAcquirePermission()) {
            return new Reply<>(Status.NOT_SENT, null, null, false);
        }

        long startedNanos = System.nanoTime();
        GatedBody body = new GatedBody(mapper.writeValueAsBytes(input), deadline, witness);
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(callTimeout)
                .header("Content-Type", "application/json").PUT(body).build();
        CompletableFuture<HttpResponse<byte[]>> pending = client.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
        try {
            HttpResponse<byte[]> response = pending.get(callTimeout.toNanos(), TimeUnit.NANOSECONDS);
            int httpStatus = response.statusCode();
            Reply<T> reply = read(httpStatus, response.body(), responseType, matches, body.publishedAt.get());
            recordResult(mutations, startedNanos, httpStatus, reply.status());
            return reply;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            pending.cancel(true);
            return failed(mutations, startedNanos, body, error);
        } catch (ExecutionException | TimeoutException error) {
            pending.cancel(true);
            return failed(mutations, startedNanos, body, error);
        }
    }

    private <T> Reply<T> lookup(URI uri, Class<T> responseType, Predicate<T> matches) {
        if (!lookups.tryAcquirePermission()) {
            return new Reply<>(Status.NOT_SENT, null, null, false);
        }
        long startedNanos = System.nanoTime();
        try {
            return lookupClient.get().uri(uri).exchange((request, response) -> {
                int httpStatus = response.getStatusCode().value();
                Reply<T> reply = read(httpStatus, response.getBody().readAllBytes(), responseType, matches, null);
                recordResult(lookups, startedNanos, httpStatus, reply.status());
                return reply;
            });
        } catch (RestClientException error) {
            return failed(lookups, startedNanos, null, error);
        }
    }

    private void recordResult(CircuitBreaker breaker, long startedNanos, int httpStatus, Status status) {
        long elapsedNanos = System.nanoTime() - startedNanos;
        if (status == Status.TEMPORARY || status == Status.INVALID_RESPONSE) {
            breaker.onError(elapsedNanos, TimeUnit.NANOSECONDS, new IllegalStateException("PG HTTP " + httpStatus));
        } else {
            breaker.onSuccess(elapsedNanos, TimeUnit.NANOSECONDS);
        }
    }

    private <T> Reply<T> failed(CircuitBreaker breaker, long startedNanos, GatedBody body, Exception error) {
        if (body != null && body.blocked.get()) {
            breaker.releasePermission();
            return new Reply<>(Status.NOT_SENT, null, null, false);
        }
        breaker.onError(System.nanoTime() - startedNanos, TimeUnit.NANOSECONDS, error);
        return new Reply<>(Status.TEMPORARY, null, body == null ? null : body.publishedAt.get(), false);
    }

    private <T> Reply<T> read(int httpStatus, byte[] response, Class<T> type, Predicate<T> matches, Instant publishedAt) {
        Status status = switch (httpStatus) {
            case 200 -> Status.OK;
            case 404 -> Status.MISSING;
            case 409 -> Status.CONFLICT;
            case 408, 429, 500, 502, 503, 504 -> Status.TEMPORARY;
            default -> Status.INVALID_RESPONSE;
        };
        if (status != Status.OK) {
            return new Reply<>(status, null, publishedAt, true);
        }
        try {
            T value = mapper.readValue(response, type);
            if (value != null && matches.test(value)) {
                return new Reply<>(Status.OK, value, publishedAt, true);
            }
        } catch (JacksonException error) {
            log.debug("PG response could not be decoded as {}", type.getSimpleName());
        }
        return new Reply<>(Status.INVALID_RESPONSE, null, publishedAt, true);
    }

    private boolean afterDeadline(Instant deadline) {
        return deadline != null && !clock.instant().isBefore(deadline);
    }

    private static boolean isDecision(ReconciliationResult result, Instant decidedAt) {
        return result != null && result.isDecisive() && decidedAt != null;
    }

    private static Reply<Decision> decision(Reply<?> reply, Decision value) {
        return new Reply<>(reply.status(), value, reply.bodyPublishedAt(), reply.responseReceived());
    }

    private URI uri(String pgPaymentKey, String... suffix) {
        UriComponentsBuilder uri = UriComponentsBuilder.fromUri(baseUri)
                .pathSegment("internal", "v1", "transactions", "{pgPaymentKey}");
        if (suffix.length == 0) {
            return uri.encode().buildAndExpand(Map.of("pgPaymentKey", pgPaymentKey)).toUri();
        }
        return uri.pathSegment(suffix[0], "{operationKey}").encode()
                .buildAndExpand(Map.of("pgPaymentKey", pgPaymentKey, "operationKey", suffix[1])).toUri();
    }

    private final class GatedBody implements HttpRequest.BodyPublisher {
        private final HttpRequest.BodyPublisher delegate;
        private final Instant deadline;
        private final DispatchWitness witness;
        private final AtomicReference<Instant> publishedAt = new AtomicReference<>();
        private final AtomicBoolean blocked = new AtomicBoolean();

        private GatedBody(byte[] payload, Instant deadline, DispatchWitness witness) {
            this.delegate = HttpRequest.BodyPublishers.ofByteArray(payload);
            this.deadline = deadline;
            this.witness = witness;
        }

        @Override
        public long contentLength() {
            return delegate.contentLength();
        }

        @Override
        public void subscribe(Flow.Subscriber<? super ByteBuffer> downstream) {
            delegate.subscribe(new Flow.Subscriber<>() {
                private Flow.Subscription subscription;

                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    this.subscription = subscription;
                    downstream.onSubscribe(subscription);
                }

                @Override
                public void onNext(ByteBuffer bytes) {
                    Instant attemptAt = clock.instant();
                    boolean authorized = !afterDeadline(deadline) && publishedAt.get() == null
                            && witness.authorizePublication(attemptAt);
                    Instant publicationAt = clock.instant();
                    if (!authorized || (deadline != null && !publicationAt.isBefore(deadline))
                            || !publishedAt.compareAndSet(null, publicationAt)) {
                        blocked.set(publishedAt.get() == null);
                        subscription.cancel();
                        downstream.onError(new IllegalStateException("PG dispatch was not authorized"));
                        return;
                    }
                    downstream.onNext(bytes);
                }

                @Override
                public void onError(Throwable error) {
                    downstream.onError(error);
                }

                @Override
                public void onComplete() {
                    if (!blocked.get()) {
                        downstream.onComplete();
                    }
                }
            });
        }
    }

    private record ApprovalInput(String orderId, long amountInWon) {
    }

    private record RefundInput(String orderId, String approvalKey, long amountInWon) {
    }

    private record ApprovalResponse(String pgPaymentKey, String approvalKey, String orderId, long amountInWon,
                                    ReconciliationResult status, Instant decidedAt) {
    }

    private record RefundResponse(String pgPaymentKey, String refundId, String approvalKey, String orderId,
                                  long amountInWon, ReconciliationResult status, Instant decidedAt) {
    }
}
