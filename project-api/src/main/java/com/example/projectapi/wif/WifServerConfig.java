package com.example.projectapi.wif;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.time.Clock;

/** Creates the token validator, only when {@code WIF_ISSUER} is set. Without it nothing here exists. */
@Configuration
@ConditionalOnExpression("!'${WIF_ISSUER:}'.isBlank()")
class WifServerConfig {

    /** The validator always logs the complete token; WIF_LOG_SIGNATURE_CHARS applies to the Lambda side only. */
    @Bean
    WifLog wifLog() {
        return new WifLog(WifRedaction.FULL);
    }

    @Bean
    WifValidator wifValidator(Environment environment, WifLog wifLog) {
        WifValidatorConfig config = WifValidatorConfig.parse(environment::getProperty);
        return new WifValidator(config, HttpJwksSource.forIssuer(config.issuer(), wifLog), Clock.systemUTC(), wifLog);
    }
}
