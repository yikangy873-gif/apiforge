package com.lingye.server.bootstrap;

import com.lingye.server.datasource.CredentialStore;
import com.lingye.server.datasource.SecretBox;
import java.nio.file.Path;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * Spring Boot 入口（阶段3：基础设施 + 管理/正式 API 委托 Platform）。默认端口见 application.yml（18081），
 * 与旧 Main/ContractServer（18080）双轨并存。
 * 只扫描 bootstrap 包，避免把 contract/Platform 等误装成 Bean。
 */
@SpringBootApplication(scanBasePackages = {"com.lingye.server.bootstrap", "com.lingye.server.admin", "com.lingye.server.openapi", "com.lingye.server.sqlagent", "com.lingye.server.files"})
@EnableConfigurationProperties({LingyeProperties.class, LingyeHttpsProperties.class, LingyePublicHttpProperties.class})
public class LingyeApplication {

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(LingyeApplication.class);
        app.run(args);
    }

    @Bean
    Path lingyeDataDirectory(LingyeProperties properties) {
        String fromProp = properties.getData();
        if (fromProp != null && !fromProp.isBlank()) {
            return DataDirectory.resolve(fromProp);
        }
        return DataDirectory.requireFromEnv();
    }

    @Bean
    CredentialStore credentialStore(Path lingyeDataDirectory) {
        return new CredentialStore(SecretBox.load(lingyeDataDirectory));
    }
}
