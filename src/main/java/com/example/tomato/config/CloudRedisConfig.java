package com.example.tomato.config;

import org.springframework.beans.BeansException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.data.redis.autoconfigure.DataRedisProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Applies REDIS_URL (e.g., rediss://:pass@host:port) onto DataRedisProperties only when
 * non-blank, so empty default placeholders cleanly preserve local REDIS_HOST/REDIS_PORT.
 */
@Configuration
public class CloudRedisConfig {

    @Bean
    static BeanPostProcessor redisUrlPostProcessor(@Value("${REDIS_URL:}") String redisUrl) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessBeforeInitialization(Object bean, String beanName) throws BeansException {
                if (bean instanceof DataRedisProperties props && redisUrl != null && !redisUrl.isBlank()) {
                    props.setUrl(redisUrl.trim());
                }
                return bean;
            }
        };
    }
}
