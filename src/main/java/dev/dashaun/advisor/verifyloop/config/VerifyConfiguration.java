package dev.dashaun.advisor.verifyloop.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

@Configuration
public class VerifyConfiguration {

	@Bean
	Clock clock() {
		return Clock.systemDefaultZone();
	}

}
