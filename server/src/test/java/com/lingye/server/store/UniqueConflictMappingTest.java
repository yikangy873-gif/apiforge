package com.lingye.server.store;

import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import static org.junit.jupiter.api.Assertions.*;

class UniqueConflictMappingTest {
    static PSQLException violation(String constraint) {
        return new PSQLException(new ServerErrorMessage("SERROR\0C23505\0Mduplicate key value violates unique constraint\0n" + constraint + "\0"));
    }

    @Test void namesTheConstraintAndIsNotAVersionConflict() {
        var error = PostgresCatalogRepository.uniqueConflict(violation("uq_ly_endpoint_app_name"));
        assertEquals(409, error.status);
        assertEquals("UNIQUE_CONFLICT", error.resolvedCode());
        assertEquals("本应用已有同名接口，请换一个名称", error.getMessage());
        assertEquals("已有同名数据源，请换一个名称", PostgresCatalogRepository.uniqueConflict(violation("uq_ly_datasource_name")).getMessage());
        assertEquals("配置或路由冲突", PostgresCatalogRepository.uniqueConflict(violation("uq_unknown")).getMessage());
    }
}
