package com.lingye.server.contract;

import com.lingye.server.idempotency.ExecutionAttempt;
import com.lingye.server.transform.BusinessScriptDatabase;
import com.lingye.server.transform.GroovyResponseTransform;
import java.util.LinkedHashMap;
import java.util.Map;

/** Per-invocation evidence; never infers rollback for external systems. */
final class InvocationEffects {
    BusinessScriptDatabase database;
    private final ExecutionAttempt attempt;
    private int externalAttempts;
    private int externalResponses;
    private boolean externalUnknown;

    InvocationEffects(ExecutionAttempt attempt) { this.attempt = attempt; }

    GroovyResponseTransform.RuntimeContext observe(GroovyResponseTransform.RuntimeContext context) {
        return new GroovyResponseTransform.RuntimeContext(context.request(), context.params(), options -> {
            // The remote call is the side effect. Mark before it leaves this process.
            if (attempt != null) attempt.markStarted();
            externalAttempts++;
            try {
                Map<String, Object> response = context.http().request(options);
                externalResponses++;
                return response;
            } catch (RuntimeException failure) {
                externalUnknown = true;
                throw failure;
            }
        }, context.deadlineNanos());
    }

    Map<String, Object> snapshot() {
        if (database == null && externalAttempts == 0) return Map.of();
        String status = database == null ? "not_applicable" : database.transactionStatus();
        int committed = database == null ? 0 : database.committedCount();
        boolean sequence = database != null && database.sequenceEffectsPossible();
        boolean possible = committed > 0 || "unknown".equals(status) || externalAttempts > 0 || sequence;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("transactionStatus", status);
        result.put("committedTransactions", committed);
        result.put("rolledBackTransactions", database == null ? 0 : database.rolledBackCount());
        result.put("externalCallsAttempted", externalAttempts);
        result.put("externalResponsesReceived", externalResponses);
        result.put("externalOutcome", externalUnknown ? "unknown" : externalAttempts > 0 ? "response_received" : "not_applicable");
        result.put("sequenceEffectsPossible", sequence);
        result.put("sideEffectsPossible", possible);
        result.put("safeToRetry", !possible);
        return result;
    }

    boolean unknown() {
        return externalUnknown || database != null && "unknown".equals(database.transactionStatus());
    }
}
