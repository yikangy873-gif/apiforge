package com.sharedagent.security;

import com.sharedagent.core.AdminController;
import com.sharedagent.sql.SqlProposalValidator;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SqlSpecificationTest {
    @Test void specificationIsTheActualGenerationPrompt() {
        var spec = new AdminController(null, null, null).sqlSpecification();
        assertEquals(SqlProposalValidator.systemPrompt(), spec.get("prompt"));
        assertEquals(true, spec.get("readOnly"));
        assertEquals("global", spec.get("scope"));
    }
}
