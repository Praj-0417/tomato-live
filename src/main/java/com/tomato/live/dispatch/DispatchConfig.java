package com.tomato.live.dispatch;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(DispatchProperties.class)
public class DispatchConfig {
}
