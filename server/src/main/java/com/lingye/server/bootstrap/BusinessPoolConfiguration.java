package com.lingye.server.bootstrap;

import com.lingye.server.datasource.BusinessDataSourcePool;
import com.lingye.server.datasource.HikariBusinessDataSourcePool;
import jakarta.annotation.PreDestroy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class BusinessPoolConfiguration {
    private final HikariBusinessDataSourcePool.SimpleRegistry registry = new HikariBusinessDataSourcePool.SimpleRegistry();

    @Bean
    BusinessDataSourcePool.Registry businessDataSourcePoolRegistry() {
        return registry;
    }

    @PreDestroy
    void shutdownPools() {
        registry.closeAll();
    }
}
