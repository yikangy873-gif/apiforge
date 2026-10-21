import { describe, expect, it } from 'vitest'
import { flowErrors, moveStep, requestInputStamp } from './flowConfig'
describe('workflow configuration',()=>{
 it('includes headers in request identity and normalizes valid JSON formatting',()=>{
  expect(requestInputStamp('{}',{'x-tenant':'a'})).not.toBe(requestInputStamp('{}',{'x-tenant':'b'}))
  expect(requestInputStamp(' { } ',{})).toBe(requestInputStamp({},{}))
 })
 it('reorders immutably and flags duplicate names',()=>{
  const steps=[{name:'a',type:'sql' as const,sql:'SELECT 1'}, {name:'b',type:'sql' as const,sql:'SELECT 2'}]
  expect(moveStep(steps,1,-1).map(s=>s.name)).toEqual(['b','a'])
  expect(steps[0]?.name).toBe('a')
  expect(flowErrors({steps:[steps[0]!,steps[0]!]}).join()).toContain('重复')
 })
})
