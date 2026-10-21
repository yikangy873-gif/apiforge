package com.lingye.server.bootstrap;

import com.lingye.server.datasource.CredentialStore;
import com.lingye.server.datasource.SecretBox;
import java.nio.file.Path;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * 唯一后端入口：管理/正式 API 委托 Platform。默认端口见 application.yml（LINGYE_PORT，默认 18080）。
 * 元库由 Platform 按 LINGYE_CATALOG_MODE 自行连接与迁移，因此关闭 Spring 的 DataSource/Flyway 自动配置，
 * 文件目录模式无需 PostgreSQL。只扫描列出的包，避免把 contract/Platform 等误装成 Bean。
 */
@SpringBootApplication(scanBasePackages = {"com.lingye.server.bootstrap", "com.lingye.server.admin", "com.lingye.server.openapi", "com.lingye.server.sqlagent", "com.lingye.server.files"},
        excludeName = {
                "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
                "org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration",
                "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
                "org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration",
                "org.springframework.boot.jdbc.autoconfigure.health.DataSourceHealthContributorAutoConfiguration",
                "org.springframework.boot.jdbc.autoconfigure.metrics.DataSourcePoolMetricsAutoConfiguration",
                "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration",
                "org.springframework.boot.flyway.autoconfigure.FlywayEndpointAutoConfiguration"})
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
