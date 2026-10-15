/** Identities are case-sensitive: PostgreSQL quoted identifiers can differ only by case. */
export interface TableSelection { schema: string; name: string }
export interface CatalogTable extends TableSelection { comment?: string | null; kind?: string }
export interface SqlTableReference extends TableSelection { aliases: string[]; roles: string[] }
export interface SqlTableAnalysis { tables: SqlTableReference[]; status: 'valid' | 'unverified' | 'invalid'; message?: string }
export interface TableColumn { name: string; type: string; nullable: boolean; defaultValue?: string | null; comment?: string | null; primaryKey: boolean; unique: boolean }
export interface TableForeignKey { name: string; columns: string[]; referencedSchema: string; referencedTable: string; referencedColumns: string[] }
export interface TableStructure extends TableSelection { comment?: string | null; columns: TableColumn[]; foreignKeys: TableForeignKey[]; fetchedAt: string }
export interface ContextTable extends TableSelection { manual: boolean; sql: boolean; aliases: string[]; roles: string[]; requestKeys: string[]; structure?: TableStructure }
export function tableKey(table: TableSelection): string { return JSON.stringify([table.schema || '', table.name]) }

export function mergeTableContext(manual: TableSelection[], sql: SqlTableReference[], structures: Record<string, TableStructure>, datasourceSchema = ''): ContextTable[] {
  const rows = new Map<string, ContextTable>()
  const add = (table: TableSelection, source: 'manual' | 'sql', reference?: SqlTableReference) => {
    const requestKey = tableKey(table)
    const qualified = !table.schema && datasourceSchema ? { ...table, schema: datasourceSchema } : table
    const structure = structures[requestKey] || structures[tableKey(qualified)]
    const resolved = structure || qualified
    const key = tableKey(resolved)
    let row = rows.get(key)
    if (!row) {
      row = { schema: resolved.schema || '', name: resolved.name, manual: false, sql: false, aliases: [], roles: [], requestKeys: [], structure }
      rows.set(key, row)
    }
    row[source] = true
    row.requestKeys = [...new Set([...row.requestKeys, requestKey])]
    if (structure) row.structure = structure
    if (reference) {
      row.aliases = [...new Set([...row.aliases, ...reference.aliases])]
      row.roles = [...new Set([...row.roles, ...reference.roles])]
    }
  }
  manual.forEach(table => add(table, 'manual'))
  sql.forEach(table => add(table, 'sql', table))
  return [...rows.values()]
}

export function updateSqlTableReferences(previous: SqlTableReference[], analysis: SqlTableAnalysis): SqlTableReference[] {
  return analysis.status === 'valid' ? analysis.tables : previous
}
