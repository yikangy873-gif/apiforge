package com.lingye.server.contract;

import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 配置指纹金标准：值由重构前的 Platform.configStamp 生成（2026-10-21）。已发布与已测试的指纹持久化在目录中，
 * 这里任何一项变化都意味着全部既有接口会被误判为“已修改/需重测”，不得为了让测试通过而改金标准。
 */
class ConfigFingerprintTest {
    private static final Map<String, String> GOLDEN = Map.of(
            "plain", "c7UmC3zb5eCYlGAvrGnl2WGsjvBhpf8Ksuq6u/hvU+w=\nConfig[responseShape=rows, responseTemplate=, successCode=0000, successMessage=成功, failureCode=9999, failureMessage=失败, responseEncoding=legacy]",
            "rich", "Kl+MvaFc1HUFZFk/rP6JVfqfapD5cL+1hGvjT/1SDJs=\nConfig[responseShape=object, responseTemplate={\"n\":\"${n}\"}, successCode=OK, successMessage=好, failureCode=ERR, failureMessage=坏, responseEncoding=structured]\nresponseScript=return [ok: true]\nhttp-route:custom:201\nhttp-transport:http",
            "flow", "xRiiuumEj4dbywExhn80IlOhpQ/OlI1Q7zx4wT1WZkE=\nConfig[responseShape=rows, responseTemplate=, successCode=0000, successMessage=成功, failureCode=9999, failureMessage=失败, responseEncoding=legacy]\nworkflow\n{\"steps\":[{\"a\":{\"b\":3,\"y\":2},\"z\":1}],\"version\":1}\n{\"code\":\"0000\",\"rows\":{\"ref\":\"$.steps[0]\"}}\nhttp-transport:both",
            "groovy-only", "Syf52Q8LnJ79aUbZAAhh7Y67Zs1O9eXrvwDzNlEbEuo=\nConfig[responseShape=rows, responseTemplate=, successCode=0000, successMessage=成功, failureCode=9999, failureMessage=失败, responseEncoding=legacy]\nresponseScript=return [ok: true]");

    @Test void fingerprintsStayByteIdenticalToPersistedFormat() throws Exception {
        for (Platform.Endpoint endpoint : FingerprintFixtures.endpoints()) {
            assertEquals(GOLDEN.get(endpoint.id), ConfigFingerprint.of(endpoint), endpoint.id);
        }
    }

    @Test void draftPartsMatchTheSavedEndpointFingerprint() throws Exception {
        for (Platform.Endpoint e : FingerprintFixtures.endpoints()) {
            var parts = new ConfigFingerprint.Parts(e.method, e.path, e.sql, e.timeoutSec, e.maxReturnRows, e.maxAffectedRows,
                    e.jsonExample, e.datasourceId, e.params, e.responseConfig(), e.mode, e.workflow, e.responseMapping,
                    e.pathMode, e.successHttpStatus, e.transport);
            assertEquals(ConfigFingerprint.of(e), ConfigFingerprint.of(parts), e.id);
        }
    }

    @Test void blankAndMissingDatasourceAreDifferentInputs() throws Exception {
        Platform.Endpoint none = FingerprintFixtures.endpoints().get(3);
        String saved = ConfigFingerprint.of(none);
        none.datasourceId = "";
        assertNotEquals(saved, ConfigFingerprint.of(none), "规范化必须在进入指纹之前完成（空串与 null 不等价）");
    }
}
