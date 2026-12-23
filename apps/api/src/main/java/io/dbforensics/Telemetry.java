package io.dbforensics;

import io.micrometer.observation.ObservationPredicate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.observation.ServerRequestObservationContext;

/**
 * Observation settings shared by metrics and traces. Prometheus scrapes and health probes hit the management port every few
 * seconds; recording them would drown real requests in traces, so they are not observed at all.
 */
@Configuration(proxyBeanMethods = false)
class Telemetry {
    @Bean
    ObservationPredicate skipManagementEndpoints() {
        return (name, context) -> !(context instanceof ServerRequestObservationContext c
            && c.getCarrier() != null && c.getCarrier().getRequestURI().startsWith("/actuator"));
    }
}
