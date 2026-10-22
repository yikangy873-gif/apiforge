package com.lingye.server.sql;

import com.lingye.server.contract.Param;
import com.lingye.server.RuleException;
import com.lingye.server.contract.Platform;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ParameterPolicyTest {
    private static final List<Param> PARAMS=List.of(new Param("ids","ids","array",true,false,false,null,"",null,"integer"));

    @Test void directParameterCastsCannotHideMismatchInParenthesesOrQuotedTypes() {
        for(String expression:List.of(
                "CAST((:ids) AS text[])", "CAST((( :ids )) AS \"text\"[])",
                "(:ids)::\"text\"[]", "(:ids)::pg_catalog.text[]",
                "CAST(:ids AS pg_catalog.text[])", ":ids::custom.int8[]",
                "CAST(:ids AS custom.\"int8\"[])", ":ids::\"BIGINT\"[]")) {
            RuleException error=assertThrows(RuleException.class,()->ParameterPolicy.validate("SELECT "+expression+" AS ids","POST",PARAMS),expression);
            assertEquals("ids",error.field);
        }
    }
    @Test void redundantParenthesesAndBuiltinQualifiedTypesRemainSupported() {
        for(String expression:List.of("CAST((:ids) AS bigint[])","((:ids))::\"int8\"[]","CAST(:ids AS pg_catalog.int8[])","(:ids)::pg_catalog.\"int8\"[]"))
            assertDoesNotThrow(()->ParameterPolicy.validate("SELECT "+expression+" AS ids","POST",PARAMS),expression);
        for(String expression:List.of("cardinality(:ids)::integer", "cardinality((:ids))::integer", "pg_catalog.cardinality(:ids)::integer", "\"select\"(:ids)::integer"))
            assertDoesNotThrow(()->ParameterPolicy.validate("SELECT "+expression+" AS count","POST",PARAMS),expression);
        RuleException mismatch=assertThrows(RuleException.class,()->ParameterPolicy.validate("SELECT((:ids))::text[] AS ids","POST",PARAMS));
        assertEquals("ids",mismatch.field);
        assertDoesNotThrow(()->ParameterPolicy.validate("SELECT :ids::bigint[] AS \"literal :ids::text[]\", ':ids::text[]' AS example","POST",PARAMS));
    }
}
