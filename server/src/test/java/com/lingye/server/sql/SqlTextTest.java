package com.lingye.server.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

public class SqlTextTest {
    @Test
    void semicolonInsideStringCommentAndDollarQuoteDoesNotSplit() {
        assertEquals(1, SqlText.split("SELECT 'a;b' AS v FROM t").size());
        assertEquals(1, SqlText.split("SELECT 'a;b' AS v FROM t -- comment ;\n").size());
        assertEquals(1, SqlText.split("SELECT 'a;b' AS v /* ; */ FROM t").size());
        assertEquals(1, SqlText.split("SELECT $$a;b$$ AS v FROM t").size());
        assertEquals(2, SqlText.split("SELECT 'a;b' AS v FROM t; SELECT 1 AS n").size());
    }

    @Test
    void castAfterNamedParameterIsNotAnotherParameter() {
        SqlText.Bound bound = SqlText.bind("select :staffId::numeric, :orderId");
        assertEquals(java.util.List.of("staffId", "orderId"), bound.names());
        assertEquals("select ?::numeric, ?", bound.sql());
        assertFalse(bound.sql().contains(":staffId"));
        assertFalse(bound.sql().contains(":orderId"));
    }

    @Test
    void parameterInsideStringOrCommentIsNotBound() {
        SqlText.Bound bound = SqlText.bind("SELECT ':staffId::numeric' AS v -- :orderId\nFROM t WHERE id = :orderId");
        assertEquals(java.util.List.of("orderId"), bound.names());
        assertTrue(bound.sql().contains("':staffId::numeric'"));
    }

    @Test
    void withSampleIsOneStatementAndKeepsCast() throws Exception {
        String sql = sample();
        assertEquals(1, SqlText.split(sql).size());
        SqlText.Bound bound = SqlText.bind(SqlText.split(sql).get(0));
        assertEquals(java.util.List.of("staffId", "orderId"), bound.names());
        assertTrue(bound.sql().contains("?::numeric"));
        assertTrue(bound.sql().contains("= ?"));
        assertFalse(bound.sql().contains(":staffId"));
        assertFalse(bound.sql().contains(":orderId"));
        assertFalse(bound.names().contains("numeric"));
    }

    /** 从 classpath fixtures 读取，不再依赖 /home/box/... 绝对路径。 */
    public static String sample() throws Exception {
        try (InputStream in = SqlTextTest.class.getResourceAsStream("/fixtures/section8-sample.sql")) {
            if (in == null) {
                throw new IllegalStateException("classpath 缺少 /fixtures/section8-sample.sql");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        }
    }
}
