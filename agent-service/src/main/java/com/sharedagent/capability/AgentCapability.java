package com.sharedagent.capability;

import tools.jackson.databind.JsonNode;
import java.util.List;

/** A capability owns its schema and policy. The common task layer never exposes file or SQL execution tools. */
public interface AgentCapability {
    record Diagnostic(String code,String message) {}
    String id();
    String contractVersion();
    String artifactType();
    JsonNode outputSchema();
    default JsonNode outputSchema(JsonNode context) { return outputSchema(); }
    String systemPrompt();
    /** Capability-owned guidance derived from the current frozen input, repeated on continuations and repairs. */
    default String systemPrompt(JsonNode context) { return systemPrompt(); }
    void validateContext(JsonNode context);
    List<Diagnostic> validate(JsonNode context,JsonNode output);
    /** Evidence is paired by the task service from previously validated questions and caller answers. */
    default List<Diagnostic> validate(JsonNode context,JsonNode output,JsonNode clarifications) { return validate(context,output); }
}
