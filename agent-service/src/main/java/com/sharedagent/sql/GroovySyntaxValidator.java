package com.sharedagent.sql;

import static com.sharedagent.sql.SqlProposalValidator.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.codehaus.groovy.control.SourceUnit;

/** Parse only. No compilation, AST transforms, script execution or business-runtime dependency. */
final class GroovySyntaxValidator {
    private GroovySyntaxValidator() {}

    static void validate(String script) {
        require(script != null && !script.isBlank() && script.getBytes(StandardCharsets.UTF_8).length <= 16_384,
            "GROOVY_SYNTAX", "Groovy 返回脚本必须是完整且不超过 16 KiB 的文本");
        require(script.indexOf('@') < 0 && script.indexOf('\\') < 0, "GROOVY_UNSUPPORTED",
            "受限 Groovy 返回脚本不支持注解、依赖加载或反斜杠转义，请返回受支持的完整脚本");
        int nesting=0;
        for(char ch:script.toCharArray()) {
            if(ch=='(' || ch=='[' || ch=='{') require(++nesting <= 64,"GROOVY_SYNTAX","Groovy 返回脚本语法嵌套过深，请简化完整脚本");
            else if(ch==')' || ch==']' || ch=='}') nesting--;
        }
        SourceUnit source=SourceUnit.create("ResponseTransform.groovy",script);
        try {
            // SourceUnit's parser reports grammar errors while building its syntax AST at CONVERSION.
            // This never invokes CompilationUnit phases, AST transformations, bytecode or a script runner.
            source.parse(); source.completePhase(); source.nextPhase(); source.convert();
        } catch(Exception | StackOverflowError error) {
            String position="";
            if(source.getErrorCollector().getErrorCount()>0) {
                var syntax=source.getErrorCollector().getSyntaxError(0);
                if(syntax!=null)position="（第 "+syntax.getStartLine()+" 行，第 "+syntax.getStartColumn()+" 列）";
            }
            throw fail("GROOVY_SYNTAX","Groovy 返回脚本语法无效"+position
                +"；请检查 Map/List 的 []、闭包 {}、调用 () 和引号是否闭合，修复后返回完整脚本，不能只返回缺失字符或局部片段");
        } finally {
            try { source.getClassLoader().close(); } catch(IOException ignored) { /* no script classes are generated */ }
        }
    }
}
