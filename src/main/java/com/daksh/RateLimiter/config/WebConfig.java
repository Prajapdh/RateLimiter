package com.daksh.RateLimiter.config;

import com.daksh.RateLimiter.limiter.BucketStore;
import com.daksh.RateLimiter.limiter.InMemoryBucketStore;
import com.daksh.RateLimiter.limiter.RateLimitService;
import com.daksh.RateLimiter.web.RateLimitInterceptor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import tools.jackson.databind.json.JsonMapper;

import java.util.function.LongSupplier;

@Configuration
@EnableScheduling
@EnableConfigurationProperties(RateLimiterProperties.class)
public class WebConfig implements WebMvcConfigurer {

    private final RateLimitService rateLimitService;
    private final JsonMapper jsonMapper;

    public WebConfig(RateLimitService rateLimitService, JsonMapper jsonMapper) {
        this.rateLimitService = rateLimitService;
        this.jsonMapper = jsonMapper;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new RateLimitInterceptor(rateLimitService, jsonMapper))
                .addPathPatterns("/api/**");
    }

    @Configuration
    static class LimiterBeans {

        /** Monotonic clock in nanoseconds. Tests replace it with a controllable clock. */
        @Bean
        LongSupplier rateLimiterClock() {
            return System::nanoTime;
        }

        @Bean
        BucketStore bucketStore(LongSupplier rateLimiterClock, RateLimiterProperties properties) {
            return new InMemoryBucketStore(rateLimiterClock, properties.lockStripes());
        }

        @Bean
        RateLimitService rateLimitService(RateLimiterProperties properties, BucketStore bucketStore) {
            return new RateLimitService(properties, bucketStore);
        }
    }
}
