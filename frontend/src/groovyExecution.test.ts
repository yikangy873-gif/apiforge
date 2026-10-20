import { describe, expect, it } from 'vitest'
import { GroovyExecutionChoice, groovyEntryTemplate } from './groovyExecution'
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
    expect(input.responseScript).not.toContain('rows')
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
    expect(input.responseScript).toContain('params.data?.phone')
    expect(input.responseScript).toContain('data: result')
    state.switch(input, false)
    expect(input.responseScript).toBe('return [code: 200, data: rows]')
  })
  it('upgrades only known starter scripts when loading a saved Groovy endpoint', () => {
    const state = new GroovyExecutionChoice(), input = { ...form(), sql: '', responseScript: 'return [code: 200, data: rows]' }
    state.load(input)
    expect(input.responseScript).toContain('class GroovyExample')
    input.responseScript = 'return [code: 200, data: rows, custom: true]'
    state.load(input)
    expect(input.responseScript).toContain('custom: true')
  })
  it('defaults new endpoints to SQL but recognizes saved pure scripts', () => {
    const state = new GroovyExecutionChoice()
    expect(state.onlyGroovy).toBe(false)
    state.load({ ...form(), sql: '' })
    expect(state.onlyGroovy).toBe(true)
    expect(groovyEntryTemplate).toContain('invoke(Map params, String currentEnv)')
  })
})
