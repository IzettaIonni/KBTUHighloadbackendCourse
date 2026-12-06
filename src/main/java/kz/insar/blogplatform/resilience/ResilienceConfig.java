package kz.insar.blogplatform.resilience;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

@Configuration
public class ResilienceConfig {

    @Bean
    public Resilience resilience(@Value("${blog.resilience.enabled:false}") boolean enabled,
                                 @Value("${blog.resilience.write-rate:1000}") int writeRate,
                                 @Value("${blog.resilience.write-concurrency:8}") int writeConcurrency,
                                 @Value("${blog.resilience.write-wait:20ms}") Duration writeWait,
                                 ObjectProvider<MeterRegistry> registry) {
        System.out.println("Resilience: " + (enabled
                ? "circuit breakers on, write rate " + writeRate + "/s, write bulkhead " + writeConcurrency
                : "off"));
        return new Resilience(enabled, writeRate, writeConcurrency, writeWait,
                registry.getIfAvailable(SimpleMeterRegistry::new));
    }
}
