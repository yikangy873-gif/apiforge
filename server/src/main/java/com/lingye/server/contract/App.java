package com.lingye.server.contract;

/** 应用：接口按应用分组，code 作为默认前缀路径的一段。 */
public final class App {
    public final String id; public String name; public String code; public long rowVersion = 1L; public final String createdAt; public String updatedAt;
    App(String id, String name, String code, String createdAt) { this(id, name, code, createdAt, createdAt); }
    App(String id, String name, String code, String createdAt, String updatedAt) { this.id = id; this.name = name; this.code = code; this.createdAt = createdAt; this.updatedAt = updatedAt; }
}
