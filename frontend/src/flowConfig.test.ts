import { describe, expect, it } from 'vitest'
import { convertScript, flowErrors, moveStep, requestInputStamp } from './flowConfig'
import { endpointStamp } from './stamp'
import { testRequest } from './workflow'
import type { EndpointInput } from './types'
const input: EndpointInput = { name:'test',path:'/x',method:'POST',datasourceId:'ds',jsonExample:'{}',params:[],sql:'SELECT 1 AS id',timeoutSec:5,maxReturnRows:10,maxAffectedRows:2 }
describe('workflow configuration',()=>{
 it('includes headers in request identity and normalizes valid JSON formatting',()=>{
  expect(requestInputStamp('{}',{'x-tenant':'a'})).not.toBe(requestInputStamp('{}',{'x-tenant':'b'}))
  expect(requestInputStamp(' { } ',{})).toBe(requestInputStamp({},{}))
 })
 it('preserves a complete script as one step and maps legacy rows shell',()=>{
  const converted=convertScript(input)
  expect(converted.workflow?.steps).toHaveLength(1)
  expect(converted.workflow?.steps[0]?.sql).toBe(input.sql)
  expect(converted.responseMapping).toEqual({rows:{ref:'/steps/main/data'}})
  expect(input.mode).toBeUndefined()
 })
 it('keeps the actual parameter name binding when sourceKey was only import metadata',()=>{
  const converted=convertScript({...input,params:[{name:'id',sourceKey:'customer_id',type:'integer',required:true}]})
  expect(converted.workflow?.steps[0]?.bindings?.id).toEqual({ref:'/request/body/id'})
 })
 it('maps custom envelope and result codes without changing source',()=>{
  const converted=convertScript({...input,responseShape:'array',responseTemplate:'{"code":"old","data":{{data}}}',successCode:'OK'})
  expect(converted.responseMapping).toEqual({code:{literal:'OK'},data:{ref:'/steps/main/data'}})
 })
 it('workflow and mappings participate in saved identity and test request',()=>{
  const converted=convertScript(input)
  expect(endpointStamp(converted)).not.toBe(endpointStamp(input))
  const changed={...converted,responseMapping:{ref:'/steps/main/affectedRows'}}
  expect(endpointStamp(changed)).not.toBe(endpointStamp(converted))
  expect(testRequest(changed,{}).responseMapping).toEqual(changed.responseMapping)
  expect(testRequest(changed,{}).workflow).toEqual(changed.workflow)
 })
 it('reorders immutably and flags duplicate names',()=>{
  const steps=[{name:'a',type:'sql' as const,sql:'SELECT 1'}, {name:'b',type:'sql' as const,sql:'SELECT 2'}]
  expect(moveStep(steps,1,-1).map(s=>s.name)).toEqual(['b','a'])
  expect(steps[0]?.name).toBe('a')
  expect(flowErrors({steps:[steps[0]!,steps[0]!]}).join()).toContain('重复')
 })
})
