package com.lingye.server.http;

/** 正式调用从哪一个监听进来。无请求属性时按本机端口处理。 */
public enum InvocationChannel {
    LOCAL,
    PUBLIC_HTTPS,
    PUBLIC_HTTP;

    public static final String ATTRIBUTE = "com.lingye.server.http.InvocationChannel";

    public static InvocationChannel from(Object value) {
        return value instanceof InvocationChannel channel ? channel : LOCAL;
    }

    /** 本机端口不限制协议。对外端口只接受发布快照声明的协议。 */
    public boolean allows(String transport) {
        String value = EndpointTransport.stored(transport);
        return switch (this) {
            case LOCAL -> true;
            case PUBLIC_HTTPS -> EndpointTransport.HTTPS.equals(value) || EndpointTransport.BOTH.equals(value);
            case PUBLIC_HTTP -> EndpointTransport.HTTP.equals(value) || EndpointTransport.BOTH.equals(value);
        };
    }
}
