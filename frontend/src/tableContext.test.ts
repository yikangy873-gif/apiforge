import { describe, expect, it } from 'vitest'
import { mergeTableContext, tableKey, updateSqlTableReferences, type TableStructure } from './tableContext'

const structure = (schema: string, name: string): TableStructure => ({ schema, name, columns: [], foreignKeys: [], fetchedAt: '2026-10-15T00:00:00Z' })

describe('table context identity and provenance', () => {
  it('resolves an unqualified SQL table using returned metadata and merges manual provenance', () => {
    const sql = [{ schema: '', name: 'orders', aliases: ['o'], roles: ['from'] }, { schema: 'sales', name: 'orders', aliases: ['previous'], roles: ['join'] }]
    const result = mergeTableContext([{ schema: 'sales', name: 'orders' }], sql, { [tableKey(sql[0])]: structure('sales', 'orders') })
    expect(result).toHaveLength(1)
    expect(result[0]).toMatchObject({ schema: 'sales', name: 'orders', manual: true, sql: true, aliases: ['o', 'previous'], roles: ['from', 'join'] })
  })
  it('uses the configured schema for unqualified refs before loading structure', () => {
    const result = mergeTableContext([{ schema: 'business', name: 'orders' }], [{ schema: '', name: 'orders', aliases: ['o'], roles: ['read'] }], {}, 'business')
    expect(result).toHaveLength(1)
    expect(result[0]).toMatchObject({ schema: 'business', manual: true, sql: true })
    expect(result[0].requestKeys).toContain(tableKey({ schema: '', name: 'orders' }))
  })
  it('finds structures loaded through the configured schema for an unqualified SQL-only table', () => {
    const metadata = structure('business', 'orders')
    const result = mergeTableContext([], [{ schema: '', name: 'orders', aliases: [], roles: ['read'] }], { [tableKey(metadata)]: metadata }, 'business')
    expect(result[0].structure).toBe(metadata)
  })
  it('keeps names case-sensitive and schemas distinct without guessing resolution', () => {
    expect(mergeTableContext([{ schema: 'public', name: 'Orders' }], [
      { schema: 'public', name: 'orders', aliases: [], roles: [] },
      { schema: 'archive', name: 'Orders', aliases: [], roles: [] },
    ], {})).toHaveLength(3)
  })
  it('retains SQL sources after manual removal and manual sources after SQL removal', () => {
    const table = { schema: 'public', name: 'orders' }
    const sql = [{ ...table, aliases: ['o'], roles: ['from'] }]
    expect(mergeTableContext([], sql, {})[0]).toMatchObject({ manual: false, sql: true })
    expect(mergeTableContext([table], [], {})[0]).toMatchObject({ manual: true, sql: false })
  })
  it('keeps the last SQL references on partial syntax and clears only valid empty statements', () => {
    const previous = [{ schema: '', name: 'orders', aliases: ['o'], roles: ['from'] }]
    expect(updateSqlTableReferences(previous, { tables: [], status: 'invalid', message: 'SQL 不完整' })).toBe(previous)
    expect(updateSqlTableReferences(previous, { tables: [], status: 'unverified', message: 'SQL 不完整' })).toBe(previous)
    expect(updateSqlTableReferences(previous, { tables: [], status: 'valid' })).toEqual([])
  })
})
