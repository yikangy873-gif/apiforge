package com.lingye.server.files;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import jakarta.servlet.MultipartConfigElement;

/** Applies the same bounded byte limit before multipart binding starts. */
@Configuration
@EnableConfigurationProperties(FileResourceProperties.class)
public class FileResourceWebConfiguration {
    private static final long MULTIPART_OVERHEAD_BYTES = 1024 * 1024;

    @Bean
    @ConditionalOnMissingBean
    MultipartConfigElement fileMultipartConfig(FileResourceProperties properties, FileResourceService files) {
        long requestBytes = Math.addExact(properties.getMaxBytes(), MULTIPART_OVERHEAD_BYTES);
        return new MultipartConfigElement(files.multipartRoot().toString(),
                properties.getMaxBytes(), requestBytes, 0);
    }
}
