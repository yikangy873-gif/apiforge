package com.lingye.server.bootstrap;

import com.lingye.server.bootstrap.web.PublicHttpConnector;
import com.lingye.server.bootstrap.web.PublicHttpsConnector;
import com.lingye.server.contract.Platform;
import com.lingye.server.http.HttpsSettings;
import com.lingye.server.http.PublicHttpSettings;
import java.nio.file.Path;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class PlatformConfiguration {
    /** 测试可预先注册自带桩件的 Platform 单例；此时由测试负责关闭，这里不再创建。 */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(Platform.class)
    Platform platform(Path lingyeDataDirectory) {
        return Platform.open(lingyeDataDirectory);
    }

    /** 对外端口与调用地址按实际绑定端口配置；注入的 Platform 同样适用。 */
    @Bean
    ApplicationListener<WebServerInitializedEvent> platformListenPort(ObjectProvider<Platform> platform, HttpsSettings https,
            PublicHttpSettings http, PublicHttpsConnector httpsConnector, PublicHttpConnector httpConnector) {
        Platform target = platform.getObject();
        target.configurePublicAccess(https, http, httpsConnector::port, httpConnector::port);
        return event -> target.setListenPort(event.getWebServer().getPort());
    }
}
