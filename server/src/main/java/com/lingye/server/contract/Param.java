package com.lingye.server.contract;

/** 接口请求参数定义：取值来源路径、类型、必填/可空、默认值与示例。 */
public record Param(String sourceKey, String name, String type, boolean required, boolean nullable,
                    boolean hasDefault, Object defaultValue, String description, Object exampleValue, String itemType,
                    String requestPath) {
    public Param {
        if (requestPath != null && requestPath.isBlank()) requestPath = null;
    }

    public Param(String sourceKey, String name, String type, boolean required, boolean nullable,
                 boolean hasDefault, Object defaultValue, String description, Object exampleValue, String itemType) {
        this(sourceKey, name, type, required, nullable, hasDefault, defaultValue, description, exampleValue, itemType, null);
    }

    public Param(String sourceKey, String name, String type, boolean required) {
        this(sourceKey, name, type, required, !required, false, null, "", null, null, null);
    }

    /** 未配置路径时与增加该字段之前的文本一致，避免空路径单独制造新修订。 */
    @Override public String toString() {
        String text = "Param[sourceKey=" + sourceKey + ", name=" + name + ", type=" + type
                + ", required=" + required + ", nullable=" + nullable + ", hasDefault=" + hasDefault
                + ", defaultValue=" + defaultValue + ", description=" + description
                + ", exampleValue=" + exampleValue + ", itemType=" + itemType;
        if (requestPath != null) text += ", requestPath=" + requestPath;
        return text + "]";
    }
}
