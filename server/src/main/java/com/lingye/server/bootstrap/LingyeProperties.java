package com.lingye.server.bootstrap;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "lingye")
public class LingyeProperties {
    /** 平台数据目录（master.key、contract-catalog 等）；也可用环境变量 LINGYE_DATA。 */
    private String data = "";

    public String getData() {
        return data;
    }

    public void setData(String data) {
        this.data = data;
    }
}
