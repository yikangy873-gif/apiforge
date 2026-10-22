package com.lingye.server.contract;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 新增接口字段时的归类护栏：Endpoint 上每个字段都必须明确归入下面一类，漏归类直接失败。
 * <ul>
 *   <li>CONFIG：影响执行或对外契约。必须进入 ConfigFingerprint（改了才会要求重测、才会显示“草稿与线上不同”），并随发布快照保存。</li>
 *   <li>EDITOR：随草稿保存的编辑元数据，不影响执行，不进指纹。</li>
 *   <li>STATE：服务端维护的标识、测试证明、发布状态、时间戳与派生数据。</li>
 * </ul>
 * 前端“有未保存修改”的字段清单在 frontend/src/stamp.ts，由类型检查保证覆盖 EndpointInput 的全部字段。
 */
class EndpointFieldCoverageTest {
    static final Set<String> CONFIG = Set.of("method", "path", "pathMode", "successHttpStatus", "transport", "datasourceId",
            "jsonExample", "params", "sql", "timeoutSec", "maxReturnRows", "maxAffectedRows", "mode", "workflow", "responseMapping",
            "responseScript", "responseEncoding", "responseShape", "responseTemplate",
            "successCode", "successMessage", "failureCode", "failureMessage");
    /** contentType 只接受 application/json，固定值不进指纹。 */
    static final Set<String> EDITOR = Set.of("name", "contentType", "selectedTables", "agentContext", "testInput");
    /** frozenWorkflow 由 workflow 编译而来；extensions 是目录里未建模的原样字段。 */
    static final Set<String> STATE = Set.of("id", "appId", "frozenWorkflow", "extensions",
            "testStatus", "testedStamp", "testedAt", "testedSourceVersion", "testedRevisionId", "testedRevisionNumber",
            "revisionId", "revisionNumber", "revisionSeq", "outputFields", "lastTest",
            "published", "publishedAt", "publishedStamp", "publishedRevisionId", "publishedRevisionNumber", "publishedSnapshot",
            "revisionHistory", "createdAt", "updatedAt", "rowVersion");

    /** 取值受限的字段换成另一个合法值；非法值会被规范化成默认值，起不到“改动”的作用。 */
    static final Map<String, List<String>> CHOICES = Map.of(
            "method", List.of("GET", "POST"),
            "pathMode", List.of(EndpointRoutePolicy.CUSTOM, EndpointRoutePolicy.PREFIXED),
            "transport", List.of("http", "both"),
            "mode", List.of("workflow", "script"),
            "responseEncoding", List.of("structured", "legacy"),
            "responseShape", List.of("object", "rows"));

    static final ObjectMapper JSON = new ObjectMapper();

    @Test void everyEndpointFieldIsClassified() {
        Set<String> declared = new TreeSet<>();
        for (Field field : Endpoint.class.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers()) && !field.isSynthetic()) declared.add(field.getName());
        }
        Set<String> classified = new HashSet<>(CONFIG);
        for (Set<String> group : List.of(EDITOR, STATE)) {
            for (String name : group) assertTrue(classified.add(name), name + " 被归入了多个类别");
        }
        Set<String> missing = new TreeSet<>(declared);
        missing.removeAll(classified);
        assertTrue(missing.isEmpty(), "Endpoint 新增字段未归类：" + missing
                + "。影响执行或对外契约的，加进 ConfigFingerprint 与发布快照并归入 CONFIG；否则归入 EDITOR 或 STATE。");
        Set<String> stale = new TreeSet<>(classified);
        stale.removeAll(declared);
        assertTrue(stale.isEmpty(), "归类里有已不存在的字段：" + stale);
    }

    @Test void everyConfigFieldChangesTheFingerprint() throws Exception {
        for (String name : CONFIG) {
            boolean changed = false;
            for (Endpoint endpoint : FingerprintFixtures.endpoints()) {
                String before = ConfigFingerprint.of(endpoint);
                mutate(endpoint, name);
                changed |= !before.equals(ConfigFingerprint.of(endpoint));
            }
            assertTrue(changed, name + " 改动后配置指纹不变：保存不会让测试失效，发布前也看不出草稿与线上不同");
        }
    }

    @Test void publishedSnapshotCarriesEveryConfigField() throws Exception {
        CatalogStore store = new CatalogStore(new PlatformServices(), new CatalogState(), null,
                id -> new Source(id, "s", "postgresql", "127.0.0.1", 5432, "db", "public", "u", "", "connected", null, "t", "t"));
        for (Endpoint endpoint : FingerprintFixtures.endpoints()) assertSnapshotMatches(store, endpoint, "未改动时");
        for (String name : new TreeSet<>(CONFIG)) {
            for (Endpoint endpoint : FingerprintFixtures.endpoints()) {
                mutate(endpoint, name);
                assertSnapshotMatches(store, endpoint, "改动 " + name + " 后");
            }
        }
    }

    /** 指纹不一致时逐个比对 CONFIG 字段，直接点名没有随快照保存的那个。 */
    static void assertSnapshotMatches(CatalogStore store, Endpoint endpoint, String when) throws Exception {
        PublishedSnapshot snapshot = store.snapshotOf(endpoint);
        if (ConfigFingerprint.of(endpoint).equals(ConfigFingerprint.of(snapshot))) return;
        List<String> differing = new ArrayList<>();
        for (String name : new TreeSet<>(CONFIG)) {
            Field source = Endpoint.class.getDeclaredField(name);
            Field copy;
            try { copy = PublishedSnapshot.class.getDeclaredField(name); }
            catch (NoSuchFieldException missing) { differing.add(name + "（快照没有该字段）"); continue; }
            source.setAccessible(true);
            copy.setAccessible(true);
            Object draft = source.get(endpoint), published = copy.get(snapshot);
            if (!Objects.equals(draft == null ? "" : draft, published == null ? "" : published)) differing.add(name);
        }
        fail(endpoint.id + " " + when + "发布快照与草稿指纹不一致，没有随快照保存的字段：" + differing);
    }

    @SuppressWarnings("unchecked")
    static void mutate(Endpoint endpoint, String name) throws Exception {
        Field field = Endpoint.class.getDeclaredField(name);
        field.setAccessible(true);
        Object value = field.get(endpoint);
        Class<?> type = field.getType();
        if (CHOICES.containsKey(name)) {
            List<String> choices = CHOICES.get(name);
            field.set(endpoint, choices.get(0).equals(value) ? choices.get(1) : choices.get(0));
        } else if (type == String.class) {
            field.set(endpoint, value == null ? "changed" : value + "-changed");
        } else if (type == int.class) {
            field.setInt(endpoint, field.getInt(endpoint) + 1);
        } else if (type == List.class) {
            List<Param> params = new ArrayList<>((List<Param>) value);
            params.add(new Param("extra", "extra", "string", false, true, false, null, "", null, null, "extra"));
            field.set(endpoint, params);
        } else if (JsonNode.class.isAssignableFrom(type)) {
            field.set(endpoint, JSON.readTree("{\"changed\":true}"));
        } else {
            fail(name + " 的类型 " + type.getSimpleName() + " 还没有对应的改动方式，请在 mutate 里补上");
        }
    }
}
