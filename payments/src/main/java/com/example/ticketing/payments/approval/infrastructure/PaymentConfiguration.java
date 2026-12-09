package com.example.ticketing.payments.approval.infrastructure;

import com.example.ticketing.payments.approval.application.PaymentWorker;
import com.example.ticketing.payments.approval.application.PgGateway;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.EnableScheduling;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;

@Configuration
@EnableScheduling
class PaymentConfiguration {
    @Bean
    Clock paymentClock() {
        return Clock.systemUTC();
    }

    @Bean
    PgGateway pgGateway(Environment env, Clock clock, ObjectMapper mapper) {
        var breaker = CircuitBreakerConfig.custom().slidingWindowSize(10).minimumNumberOfCalls(5)
                .waitDurationInOpenState(Duration.ofSeconds(3)).build();
        return new PgHttpGateway(URI.create(env.getRequiredProperty("payments.pg.base-url")), clock, mapper,
                env.getProperty("payments.pg.connect-timeout", Duration.class, Duration.ofSeconds(1)),
                callTimeout(env),
                CircuitBreaker.of("fake-pg-write", breaker), CircuitBreaker.of("fake-pg-lookup", breaker));
    }

    @Bean
    PaymentWorker.Settings paymentWorkerSettings(Environment env) {
        return new PaymentWorker.Settings(callTimeout(env).multipliedBy(3).plusSeconds(5),
                env.getProperty("payments.work.recovery-delay", Duration.class, Duration.ofMillis(500)));
    }

    private static Duration callTimeout(Environment env) {
        return env.getProperty("payments.pg.call-timeout", Duration.class, Duration.ofSeconds(2));
    }
}
