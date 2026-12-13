package com.example.ticketing.booking.admission.presentation;

import java.util.Map;

import org.springframework.boot.web.error.ErrorAttributeOptions;
import org.springframework.boot.webflux.error.DefaultErrorAttributes;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.http.codec.json.JacksonJsonDecoder;
import org.springframework.http.codec.json.JacksonJsonEncoder;
import org.springframework.web.ErrorResponse;
import org.springframework.web.reactive.config.WebFluxConfigurer;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.server.WebExceptionHandler;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
class BookingWebConfiguration implements WebFluxConfigurer {
    private final JsonMapper json;

    BookingWebConfiguration(JsonMapper json) {
        this.json = json;
    }

    @Override
    public void configureHttpMessageCodecs(ServerCodecConfigurer codecs) {
        var jsonVariant = MediaType.parseMediaType("application/*+json");
        codecs.defaultCodecs().jacksonJsonDecoder(new JacksonJsonDecoder(json, MediaType.APPLICATION_JSON, jsonVariant));
        codecs.defaultCodecs().jacksonJsonEncoder(new JacksonJsonEncoder(json, MediaType.APPLICATION_JSON, jsonVariant));
    }

    @Bean
    DefaultErrorAttributes bookingErrorAttributes() {
        return new DefaultErrorAttributes() {
            @Override
            public Map<String, Object> getErrorAttributes(ServerRequest request, ErrorAttributeOptions options) {
                var attributes = super.getErrorAttributes(request, options);
                attributes.remove("requestId");
                return attributes;
            }
        };
    }

    @Bean
    @Order(-2) // Copy framework error headers before Boot renders the error response at order -1.
    WebExceptionHandler errorResponseHeaders() {
        return (exchange, failure) -> {
            if (failure instanceof ErrorResponse error && !exchange.getResponse().isCommitted()) {
                exchange.getResponse().getHeaders().putAll(error.getHeaders());
            }
            return Mono.error(failure);
        };
    }
}
