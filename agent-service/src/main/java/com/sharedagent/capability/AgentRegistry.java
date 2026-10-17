package com.sharedagent.capability;

import com.sharedagent.security.ApiException;
import com.sharedagent.sql.SqlProposalValidator;
import com.sharedagent.sql.SqlDiscussion;
import com.sharedagent.sql.SqlQueryPlan;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import java.util.*;

@Component
public class AgentRegistry {
    private final Map<String,AgentCapability> agents;
    public AgentRegistry(){this(List.of(new SqlCapability()));}
    public AgentRegistry(List<AgentCapability> capabilities){
        Map<String,AgentCapability> map=new HashMap<>();for(var a:capabilities)if(map.put(a.id(),a)!=null)throw new IllegalArgumentException("duplicate capability");agents=Map.copyOf(map);
    }
    public AgentCapability get(String id){var a=agents.get(id);if(a==null)throw new ApiException(404,"AGENT_UNAVAILABLE","该 Agent 尚未接入");return a;}
    private static final class SqlCapability implements AgentCapability {
        private final SqlProposalValidator validator=new SqlProposalValidator();
        public String id(){return "sql-interface";}
        public String contractVersion(){return "sql.generate.v1";}
        public String artifactType(){return "sql-interface-proposal";}
        public JsonNode outputSchema(){return SqlProposalValidator.outputSchema();}
        public JsonNode outputSchema(JsonNode context){return SqlDiscussion.requested(context)?SqlDiscussion.schema():SqlQueryPlan.requested(context)?SqlQueryPlan.schema(context):com.sharedagent.sql.SqlModelOutput.schema();}
        public JsonNode decodeModelOutput(JsonNode context,JsonNode output){return SqlDiscussion.requested(context)?output:SqlQueryPlan.requested(context)?SqlQueryPlan.compile(context,output):com.sharedagent.sql.SqlModelOutput.decode(output);}
        public JsonNode preflight(JsonNode context){return !SqlDiscussion.requested(context)&&SqlQueryPlan.requested(context)?SqlQueryPlan.preflight(context):null;}
        public JsonNode preflight(JsonNode context,JsonNode clarifications){return !SqlDiscussion.requested(context)&&SqlQueryPlan.requested(context)?SqlQueryPlan.preflight(context,clarifications):null;}
        public String systemPrompt(){return SqlProposalValidator.systemPrompt();}
        public String systemPrompt(JsonNode context){if(!SqlDiscussion.requested(context)&&SqlQueryPlan.requested(context))return SqlQueryPlan.systemPrompt(context);return (SqlDiscussion.requested(context)?"你是 SQL Agent，只依据当前元数据讨论 SQL 接口需求，不执行任何 SQL 或工具。":systemPrompt())+com.sharedagent.sql.SqlExampleContract.requestTypeGuidance(context)+SqlDiscussion.guidance(context);}
        public void validateContext(JsonNode c){validator.validateContext(c);}
        public List<Diagnostic> validate(JsonNode c,JsonNode o,JsonNode evidence){return validator.validate(c,o,evidence).stream().map(d->new Diagnostic(d.code(),d.message())).toList();}
        public List<Diagnostic> validate(JsonNode c,JsonNode o){return validator.validate(c,o).stream().map(d->new Diagnostic(d.code(),d.message())).toList();}
    }
}
