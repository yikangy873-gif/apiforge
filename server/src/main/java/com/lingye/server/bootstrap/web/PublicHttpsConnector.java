package com.lingye.server.bootstrap.web;

import jakarta.servlet.http.HttpServletRequest;
import org.apache.catalina.connector.Connector;

/** 对外 HTTPS 连接器。实际端口在 Tomcat 绑定后才能读到，测试和门禁都走这里。 */
public final class PublicHttpsConnector {
    private volatile Connector connector;

    public void attach(Connector connector) { this.connector = connector; }

    public int port() {
        Connector current = connector;
        return current == null ? -1 : current.getLocalPort();
    }

    public boolean accepts(HttpServletRequest request) {
        int port = port();
        return port > 0 && request.getLocalPort() == port;
    }
}
