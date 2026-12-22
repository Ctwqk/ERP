package com.example.auth.config;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ClockConfig {

    /** Dates tokens and revocations. Both have to use the same clock, because they are compared by the millisecond. */
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
