package com.lingye.server.contract;

import com.lingye.server.http.InvocationChannel;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PublishedRoutesTest {
    private static final Function<String, String> CODE = appId -> "app";

    private static Endpoint published(String id, String method, String path, String transport) {
        Endpoint endpoint = new Endpoint(id, "app-id", id, path, method, "application/json", null, "",
                List.of(), "", 5, 1000, 1, "2026-10-21T00:00:00+08:00");
        endpoint.transport = transport;
        PublishedSnapshot snap = new PublishedSnapshot("rev-" + id, "stamp", method, path, "application/json", null, "",
                List.of(), 5, 1000, 1, "rows", "", "0000", "成功", "9999", "失败", "", "legacy");
        snap.transport = transport;
        endpoint.published = true;
        endpoint.publishedSnapshot = snap;
        return endpoint;
    }

    @Test void channelOnlySeesEndpointsWhoseTransportAllowsIt() {
        List<Endpoint> routes = List.of(published("get", "GET", "/q", "https"), published("post", "POST", "/q", "http"));
        var local = PublishedRoutes.choose(routes, CODE, InvocationChannel.LOCAL, "POST", "/api/open/app/q");
        assertEquals("post", local.methodHits.get(0).id);
        assertFalse(local.denied);

        var https = PublishedRoutes.choose(routes, CODE, InvocationChannel.PUBLIC_HTTPS, "POST", "/api/open/app/q");
        assertTrue(https.methodHits.isEmpty());
        assertTrue(https.denied, "同方法接口仅对 HTTP 开放：对 HTTPS 等同没有这个接口");
        assertNull(https.wrongMethod, "被拒时不能透露同路径其它方法");

        var httpWrongMethod = PublishedRoutes.choose(routes, CODE, InvocationChannel.PUBLIC_HTTP, "GET", "/api/open/app/q");
        assertTrue(httpWrongMethod.denied, "GET 仅对 HTTPS 开放，HTTP 通道上同样不可见");

        var httpsWrongMethod = PublishedRoutes.choose(routes, CODE, InvocationChannel.PUBLIC_HTTPS, "PUT", "/api/open/app/q");
        assertFalse(httpsWrongMethod.denied);
        assertEquals("get", httpsWrongMethod.wrongMethod.id, "只提示本通道可见的方法");
    }

    @Test void existsIgnoresTransportAndUnpublishedEndpoints() {
        Endpoint draft = published("draft", "GET", "/d", "https");
        draft.published = false;
        List<Endpoint> routes = List.of(published("http-only", "POST", "/h", "http"), draft);
        assertTrue(PublishedRoutes.exists(routes, CODE, "POST", "/api/open/app/h"));
        assertTrue(PublishedRoutes.exists(routes, CODE, "GET", "/api/open/app/h"), "方法不对也要进入调用链路返回 405");
        assertFalse(PublishedRoutes.exists(routes, CODE, "GET", "/api/open/app/d"));
        assertFalse(PublishedRoutes.exists(routes, CODE, "POST", null));
    }
}
