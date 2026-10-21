package com.lingye.server.bootstrap;

import com.lingye.server.bootstrap.web.PublicHttpConnector;
import com.lingye.server.bootstrap.web.PublicHttpsConnector;
import com.lingye.server.contract.Platform;
import com.lingye.server.http.HttpsSettings;
import com.lingye.server.http.PublicHttpSettings;
import java.nio.file.Path;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class PlatformConfiguration {
    @Bean(destroyMethod = "close")
    Platform platform(Path lingyeDataDirectory, HttpsSettings https, PublicHttpSettings http,
                      PublicHttpsConnector httpsConnector, PublicHttpConnector httpConnector) {
        Platform platform = Platform.open(lingyeDataDirectory);
        platform.configurePublicAccess(https, http, httpsConnector::port, httpConnector::port);
        return platform;
    }
}
