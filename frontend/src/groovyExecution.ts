import type { EndpointInput } from './types'
import { DEFAULT_GROOVY_RESPONSE_SCRIPT } from './scriptResponse'

export const groovyEntryTemplate = `class Handler {
    Object invoke(Map params, String currentEnv) {
        // params 为完整 Body；GET 接口为完整 Query。业务逻辑在此编写。
        return [code: 200, data: params]
    }
}`

export function requestScript(method: string) {
  return `return [code: 200, data: request.${method === 'GET' ? 'query' : 'body'}]`
}

// A draft-local UI preference; no new wire-format mode and no cache across endpoints.
export class GroovyExecutionChoice {
  onlyGroovy = false
  private previous: Pick<EndpointInput, 'sql' | 'datasourceId' | 'selectedTables'> | null = null
  private replacedScript: { original: string | undefined; generated: string } | null = null
  load(input?: EndpointInput) {
    this.previous = null
    this.replacedScript = null
    this.onlyGroovy = !!input && input.mode !== 'workflow' && !input.sql.trim() && !!input.responseScript?.trim()
  }
  switch(input: EndpointInput, onlyGroovy: boolean) {
    if (onlyGroovy === this.onlyGroovy) return
    if (onlyGroovy) {
      this.previous = { sql: input.sql, datasourceId: input.datasourceId, selectedTables: input.selectedTables }
      input.sql = ''
      input.selectedTables = []
      if (!input.responseScript?.trim() || input.responseScript.trim() === DEFAULT_GROOVY_RESPONSE_SCRIPT) {
        this.replacedScript = { original: input.responseScript, generated: requestScript(input.method) }
        input.responseScript = this.replacedScript.generated
      }
    } else if (this.previous) {
      Object.assign(input, this.previous)
      if (this.replacedScript && input.responseScript === this.replacedScript.generated) input.responseScript = this.replacedScript.original
      this.replacedScript = null
      this.previous = null
    }
    this.onlyGroovy = onlyGroovy
  }
}
