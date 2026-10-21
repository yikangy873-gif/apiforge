import { describe, expect, it } from 'vitest'
import { GroovyExecutionChoice, groovyEntryTemplate, groovyGuideTemplate, requestScript } from './groovyExecution'
import { DEFAULT_GROOVY_RESPONSE_SCRIPT } from './scriptResponse'
import type { EndpointInput } from './types'
const form = () => ({ mode: 'script', sql: 'SELECT :id', datasourceId: 'source', selectedTables: ['demo'], params: [{ name: 'id' }], responseScript: DEFAULT_GROOVY_RESPONSE_SCRIPT }) as unknown as EndpointInput

describe('explicit Groovy execution choice', () => {
  it('removes SQL context, preserves params and datasource, restores SQL on return', () => {
    const state = new GroovyExecutionChoice(), input = form()
    state.switch(input, true)
    expect(input.sql).toBe('')
    expect(input.selectedTables).toEqual([])
    expect(input.params).toEqual([{ name: 'id' }])
    expect(input.datasourceId).toBe('source')
    expect(input.responseScript).not.toContain('rows.singleOrNull()')
    state.switch(input, false)
    expect(input.sql).toBe('SELECT :id')
    expect(input.responseScript).toBe(DEFAULT_GROOVY_RESPONSE_SCRIPT)
    expect(input.selectedTables).toEqual(['demo'])
  })
  it('preserves custom script and drops cached SQL across endpoint loads', () => {
    const state = new GroovyExecutionChoice(), input = form()
    input.responseScript = 'return [custom: true]'
    state.switch(input, true)
    expect(input.responseScript).toBe('return [custom: true]')
    state.load(input)
    state.switch(input, false)
    expect(input.sql).toBe('')
  })
  it('replaces the old rows envelope with a complete input/output example', () => {
    const state = new GroovyExecutionChoice(), input = form()
    input.responseScript = 'return [code: 200, data: rows]'
    state.switch(input, true)
    expect(input.responseScript).toContain('invoke(Map params, String currentEnv)')
    expect(input.responseScript).toContain('params.data?.phone ?: params.phone')
    expect(input.responseScript).toContain('data: [phone: phone]')
    state.switch(input, false)
    expect(input.responseScript).toBe('return [code: 200, data: rows]')
  })
  it('upgrades only known starter scripts when loading a saved Groovy endpoint', () => {
    const state = new GroovyExecutionChoice(), input = { ...form(), sql: '', responseScript: 'return [code: 200, data: rows]' }
    state.load(input)
    expect(input.responseScript).toBe('return [code: 200, data: rows]')
    input.responseScript = 'return [code: 200, data: rows, custom: true]'
    state.load(input)
    expect(input.responseScript).toBe('return [code: 200, data: rows, custom: true]')
  })
  it('replaces DEFAULT_GROOVY_RESPONSE_SCRIPT with template when switching unsaved endpoint, and restores on switch back', () => {
    const state = new GroovyExecutionChoice(), input = form()
    input.responseScript = DEFAULT_GROOVY_RESPONSE_SCRIPT
    state.switch(input, true)
    expect(input.responseScript).toBe(groovyEntryTemplate)
    state.switch(input, false)
    expect(input.responseScript).toBe(DEFAULT_GROOVY_RESPONSE_SCRIPT)
  })
  it('preserves script when switching saved endpoint if current script equals saved script', () => {
    const state = new GroovyExecutionChoice(), input = form()
    const saved = 'return rows.singleOrNull()'
    input.responseScript = saved
    state.switch(input, true, saved)
    expect(input.responseScript).toBe(saved)
  })
  it('fills default template when switching saved endpoint with empty current script', () => {
    const state = new GroovyExecutionChoice(), input = form()
    input.responseScript = ''
    state.switch(input, true, 'return rows.singleOrNull()')
    expect(input.responseScript).toBe(groovyEntryTemplate)
  })
  it('fills default template when current script is modified to starter script different from saved script', () => {
    const state = new GroovyExecutionChoice(), input = form()
    input.responseScript = 'return rows'
    state.switch(input, true, 'return [code: 200, data: custom]')
    expect(input.responseScript).toBe(groovyEntryTemplate)
  })
  it('preserves user custom script on unsaved endpoint when switching to only Groovy', () => {
    const state = new GroovyExecutionChoice(), input = form()
    const custom = 'return [custom: true, value: 42]'
    input.responseScript = custom
    state.switch(input, true)
    expect(input.responseScript).toBe(custom)
  })
  it('defaults new endpoints to SQL but recognizes saved pure scripts', () => {
    const state = new GroovyExecutionChoice()
    expect(state.onlyGroovy).toBe(false)
    state.load({ ...form(), sql: '' })
    expect(state.onlyGroovy).toBe(true)
    expect(groovyGuideTemplate).toContain('invoke(Map params, String currentEnv)')
    expect(groovyGuideTemplate).toContain('throw new IllegalArgumentException')
    expect(groovyGuideTemplate).toContain("return [code: 200, message: '成功', data: result]")
    const lines = groovyGuideTemplate.split('\n')
    for (const keyword of ['OrchestrationContextUtil', 'http.request', 'jdbc.queryForList']) {
      const matching = lines.filter(line => line.includes(keyword))
      expect(matching.length).toBeGreaterThan(0)
      matching.forEach(line => expect(line.trimStart().startsWith('//')).toBe(true))
    }
  })
  it('provides a concise starter template with class Handler and without orchestration or http imports', () => {
    expect(groovyEntryTemplate).toContain('class Handler')
    expect(groovyEntryTemplate).toContain('invoke(Map params, String currentEnv)')
    expect(groovyEntryTemplate).toContain('params.data?.phone ?: params.phone')
    expect(groovyEntryTemplate).not.toContain('OrchestrationContextUtil')
    expect(groovyEntryTemplate).not.toContain('http.request')
    expect(requestScript('POST') === groovyEntryTemplate).toBe(true)
    expect((groovyGuideTemplate as string) !== (groovyEntryTemplate as string)).toBe(true)
    expect(groovyGuideTemplate).not.toBe(groovyEntryTemplate)
  })
})
