package com.example.ticketing.availability.reservation.infrastructure;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.time.Clock;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
class PurchaseRecoveryConfiguration {
    @Bean
    Clock ticketingClock() {
        return Clock.systemUTC();
    }
}
