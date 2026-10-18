package com.lingye.server.bootstrap.web;

import java.io.IOException;
import java.nio.channels.SocketChannel;
import org.apache.coyote.Processor;
import org.apache.coyote.http11.Http11NioProtocol;
import org.apache.coyote.http11.Http11Processor;
import org.apache.tomcat.util.net.AbstractEndpoint.Handler.SocketState;
import org.apache.tomcat.util.net.NioChannel;
import org.apache.tomcat.util.net.SocketWrapperBase;

/** Keeps Tomcat's processor lifecycle intact while exposing the current native connection to I/O guards. */
public final class DeadlineHttp11NioProtocol extends Http11NioProtocol {
    private static final ThreadLocal<SocketChannel> CURRENT = new ThreadLocal<>();

    static SocketChannel currentChannel() { return CURRENT.get(); }

    @Override protected Processor createProcessor() {
        return new Http11Processor(this, getAdapter()) {
            @Override public SocketState service(SocketWrapperBase<?> socket) throws IOException {
                // NioChannel is pooled and reused by Tomcat. Only the native SocketChannel identity is retained.
                SocketChannel channel = ((NioChannel) socket.getSocket()).getIOChannel();
                CURRENT.set(channel);
                try { return super.service(socket); }
                finally { CURRENT.remove(); }
            }
        };
    }
}
