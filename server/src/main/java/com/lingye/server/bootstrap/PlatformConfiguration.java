package com.lingye.server.bootstrap;

import com.lingye.server.contract.Platform;
import java.nio.file.Path;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class PlatformConfiguration {
    @Bean(destroyMethod = "close")
    Platform platform(Path lingyeDataDirectory) {
        return Platform.open(lingyeDataDirectory);
    }
}
