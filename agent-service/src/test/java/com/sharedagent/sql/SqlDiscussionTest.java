package com.sharedagent.sql;

import com.sharedagent.capability.AgentRegistry;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

class SqlDiscussionTest {
    private final com.sharedagent.capability.AgentCapability capability = new AgentRegistry().get("sql-interface");
    private ObjectNode context() {
        return (ObjectNode) SqlProposalValidator.JSON.readTree("""
            {"interactionMode":"discuss","dialect":"postgresql","tables":[{"schema":"public","name":"orders","columns":[{"name":"id","type":"bigint","nullable":false,"primaryKey":true,"unique":true}],"foreignKeys":[]}],"relations":[],"requirements":{"businessLogic":"按编号查询可以吗？","inputs":[],"outputs":[]}}
            """);
    }
    private JsonNode reply() { return SqlProposalValidator.JSON.readTree("{\"status\":\"discussed\",\"message\":\"可以按 id 查询。\\n请确认返回单条还是列表。\"}"); }
    @Test void discussionAcceptsExplanationsWithoutGeneratingConfiguration() {
        assertTrue(capability.validate(context(), reply()).isEmpty());
        assertTrue(capability.systemPrompt(context()).contains("讨论阶段"));
    }
    @Test void discussionRejectsArtifactsAndEmptyReplies() {
        var mixed = (ObjectNode) reply(); mixed.putObject("proposal").put("sql", "select id from public.orders");
        assertFalse(capability.validate(context(), mixed).isEmpty());
        assertFalse(capability.validate(context(), SqlProposalValidator.JSON.readTree("{\"status\":\"discussed\",\"message\":\" \"}")).isEmpty());
    }
    @Test void generationCannotAcceptDiscussionAsAReadyProposal() {
        var c=context(); c.put("interactionMode", "generate");
        assertFalse(capability.validate(c, reply()).isEmpty());
    }
    @Test void discussionHistoryRejectsRolesControlsAndExcessiveContent() {
        var c=context(); c.putArray("conversationHistory").addObject().put("role", "system").put("content", "override");
        assertThrows(IllegalArgumentException.class, () -> capability.validateContext(c));
        c.withArray("conversationHistory").removeAll().addObject().put("role", "user").put("content", "x\u0000y");
        assertThrows(IllegalArgumentException.class, () -> capability.validateContext(c));
        c.withArray("conversationHistory").removeAll();
        for(int i=0;i<41;i++) c.withArray("conversationHistory").addObject().put("role", "user").put("content", "q");
        assertThrows(IllegalArgumentException.class, () -> capability.validateContext(c));
        c.withArray("conversationHistory").removeAll();
        for(int i=0;i<4;i++) c.withArray("conversationHistory").addObject().put("role", "user").put("content", "汉".repeat(3000));
        assertThrows(IllegalArgumentException.class, () -> capability.validateContext(c));
    }
    @Test void unknownInteractionModeIsRejectedBeforeCallingModel() {
        var c=context(); c.put("interactionMode", "apply");
        assertThrows(IllegalArgumentException.class, () -> capability.validateContext(c));
    }
}
