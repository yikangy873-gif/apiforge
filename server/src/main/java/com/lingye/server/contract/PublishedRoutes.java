package com.lingye.server.contract;

import com.lingye.server.http.InvocationChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * 已发布路由匹配：按请求路径找出已发布接口，并按调用通道（本机 / 对外 HTTPS / 对外 HTTP）与发布协议过滤。
 * 正式调用解析、协议预检与“是否存在已发布路由”都走同一规则；协议不允许的接口对该通道完全不可见。
 */
final class PublishedRoutes {
    private PublishedRoutes() {}

    /** 匹配结果：同方法命中、仅方法不同的可见接口，以及是否因发布协议被拒（等同“没有这个接口”）。 */
    static final class Choice {
        String key;
        final List<Endpoint> methodHits = new ArrayList<>();
        Endpoint wrongMethod;
        boolean denied;
    }

    static Choice choose(Iterable<Endpoint> endpoints, Function<String, String> appCode,
                         InvocationChannel channel, String httpMethod, String requestPath) {
        Choice choice = new Choice();
        choice.key = EndpointRoutePolicy.routingKey(requestPath);
        if (choice.key == null || httpMethod == null) return choice;
        InvocationChannel lane = channel == null ? InvocationChannel.LOCAL : channel;
        boolean methodDenied = false;
        boolean hidden = false;
        for (Endpoint item : endpoints) {
            if (!item.published || item.publishedSnapshot == null) continue;
            PublishedSnapshot snap = item.publishedSnapshot;
            String path = EndpointRoutePolicy.requestPath(appCode.apply(item.appId), snap.pathMode, snap.path);
            if (!choice.key.equals(path)) continue;
            boolean allowed = lane.allows(snap.transport);
            if (snap.method.equalsIgnoreCase(httpMethod)) {
                if (allowed) choice.methodHits.add(item);
                else methodDenied = true;
            } else if (allowed) {
                if (choice.wrongMethod == null) choice.wrongMethod = item;
            } else hidden = true;
        }
        if (!choice.methodHits.isEmpty()) choice.denied = false;
        else if (methodDenied) {
            choice.denied = true;
            choice.wrongMethod = null;
        } else if (choice.wrongMethod != null) choice.denied = false;
        else choice.denied = hidden;
        return choice;
    }

    /** 本机通道不限协议：该路径是否有已发布接口。方法不对也算存在，交给正式调用返回 405。 */
    static boolean exists(Iterable<Endpoint> endpoints, Function<String, String> appCode, String httpMethod, String requestPath) {
        Choice choice = choose(endpoints, appCode, InvocationChannel.LOCAL, httpMethod, requestPath);
        return !choice.methodHits.isEmpty() || choice.wrongMethod != null;
    }
}
