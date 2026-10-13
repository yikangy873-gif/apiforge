import { describe, expect, it } from 'vitest'
import { editIndent, insertIndentedLine, tidySqlWhitespace, findMatches, lineSelection, EditorHistory } from './editorText'

describe('editor indentation', () => {
  it('inserts to the next tab stop without changing surrounding SQL', () => {
    expect(editIndent('abc', 1, 1)).toEqual({ text: 'a bc', start: 2, end: 2 })
  })
  it('handles the first empty line without indenting the following line', () => {
    expect(editIndent('\nSELECT 1', 0, 0)).toEqual({ text: '  \nSELECT 1', start: 2, end: 2 })
    expect(editIndent('\nSELECT 1', 0, 1)).toEqual({ text: '  \nSELECT 1', start: 2, end: 3 })
  })
  it('indents selected lines but excludes a following line selected only at its start', () => {
    expect(editIndent('one\ntwo\nthree', 0, 8)).toEqual({ text: '  one\n  two\nthree', start: 2, end: 12 })
  })
  it('dedents mixed indentation and preserves the selection', () => {
    expect(editIndent('  one\n\ttwo\nthree', 2, 10, true)).toEqual({ text: 'one\ntwo\nthree', start: 0, end: 7 })
  })
  it('continues leading indentation on Enter', () => {
    expect(insertIndentedLine('  SELECT 1', 10, 10)).toEqual({ text: '  SELECT 1\n  ', start: 13, end: 13 })
    expect(insertIndentedLine('    value', 2, 2)).toEqual({ text: '  \n    value', start: 5, end: 5 })
  })
})

describe('safe SQL whitespace cleanup', () => {
  it('normalizes indentation and trailing whitespace outside protected SQL regions', () => {
    expect(tidySqlWhitespace('\tSELECT :staffId::numeric  \n\tFROM staff;\t')).toBe('  SELECT :staffId::numeric\n  FROM staff;')
  })
  it('preserves every character within strings, quoted names and dollar quotes', () => {
    const sql = "\tSELECT 'first  \n\tsecond', \"name  \n\tpart\", $body$ begin  \n\tend $body$, $$ x  \n\ty $$;  "
    expect(tidySqlWhitespace(sql)).toBe("  SELECT 'first  \n\tsecond', \"name  \n\tpart\", $body$ begin  \n\tend $body$, $$ x  \n\ty $$;")
  })
  it('preserves comments, nested block comments, escaped quotes and unfinished strings', () => {
    const sql = "\tSELECT E'it\\'s  \n\ttext';  -- comment  \n/* outer\n\t/* inner */  \n\tend */  \nSELECT 'unfinished  \n\tvalue  "
    expect(tidySqlWhitespace(sql)).toBe("  SELECT E'it\\'s  \n\ttext';  -- comment  \n/* outer\n\t/* inner */  \n\tend */\nSELECT 'unfinished  \n\tvalue  ")
  })
  it('does not mistake a standard PostgreSQL string ending in a backslash for an escape string', () => {
    const sql = "SELECT 'path\\', 'first  \n\tsecond';  "
    expect(tidySqlWhitespace(sql)).toBe("SELECT 'path\\', 'first  \n\tsecond';")
  })
})

describe('editor navigation', () => {
  it('finds literal case-insensitive text without interpreting regular expressions', () => {
    expect(findMatches('SELECT :id, :ID, x', ':id')).toEqual([7, 12])
    expect(findMatches('a.b axb', '.')).toEqual([1])
    expect(findMatches('abc', '')).toEqual([])
  })
  it('clamps jump targets to the document and selects the target line', () => {
    expect(lineSelection('one\ntwo\n', 2)).toEqual({ start: 4, end: 7, line: 2 })
    expect(lineSelection('one\ntwo\n', 99)).toEqual({ start: 8, end: 8, line: 3 })
    expect(lineSelection('one\ntwo', 0)).toEqual({ start: 0, end: 3, line: 1 })
  })
})

describe('editor undo', () => {
  it('restores exact SQL and selection after formatting, and discards redo after a new edit', () => {
    const history = new EditorHistory({ text: '\tSELECT 1  ', start: 4, end: 7 })
    history.record({ text: '  SELECT 1', start: 4, end: 7 })
    expect(history.undo()).toEqual({ text: '\tSELECT 1  ', start: 4, end: 7 })
    expect(history.redo()).toEqual({ text: '  SELECT 1', start: 4, end: 7 })
    history.undo()
    history.record({ text: 'SELECT 2', start: 8, end: 8 })
    expect(history.redo()).toBeUndefined()
  })
})

import { sqlParameterAt, statementStartLine } from './editorText'
it('locates SQL binds without treating casts or literals as parameters', () => {
  const sql = "SELECT ':skip', $$:skip$$, :id::numeric -- :skip"
  expect(sqlParameterAt(sql, sql.indexOf(':id') + 2)).toBe('id')
  expect(sqlParameterAt(sql, sql.indexOf(':skip') + 2)).toBeNull()
  expect(sqlParameterAt(sql, sql.indexOf('numeric') + 2)).toBeNull()
})
it('locates a statement when diagnostics have no source range', () => {
  expect(statementStartLine("SELECT ';' AS v;\n-- comment;\n\nSELECT $$;$$ AS n;\nUPDATE t SET a=1", 2)).toBe(4)
  expect(statementStartLine('SELECT 1;\nSELECT 2', 2)).toBe(2)
})
it('nested block comments do not create navigation targets or change protected text', () => {
  const sql = 'SELECT 1 AS n /* outer /* inner */ :hidden;  */;\nSELECT :visible AS n'
  expect(sqlParameterAt(sql, sql.indexOf(':hidden') + 2)).toBeNull()
  expect(statementStartLine(sql, 2)).toBe(2)
  expect(tidySqlWhitespace(sql)).toBe(sql)
})

import { formatJson, minifyJson, compactJson, formatSql } from './editorText'

describe('formatJson and formatSql', () => {
  it('formats unformatted JSON with 2 space indentation', () => {
    const raw = '{"staff_id":"6","staff_name":"周八","active":true}'
    const result = formatJson(raw)
    expect(result.error).toBeUndefined()
    expect(result.changed).toBe(true)
    expect(result.formatted).toBe('{\n  "staff_id": "6",\n  "staff_name": "周八",\n  "active": true\n}')
  })

  it('handles invalid JSON gracefully without throwing', () => {
    const raw = '{"staff_id": '
    const result = formatJson(raw)
    expect(result.error).toBeDefined()
    expect(result.changed).toBe(false)
    expect(result.formatted).toBe(raw)
  })

  it('minifies formatted JSON into a single compact line', () => {
    const pretty = '{\n  "staff_id": 6,\n  "staff_name": "周八"\n}'
    const result = minifyJson(pretty)
    expect(result.error).toBeUndefined()
    expect(result.changed).toBe(true)
    expect(result.formatted).toBe('{"staff_id":6,"staff_name":"周八"}')
    expect(compactJson(pretty).formatted).toBe('{"staff_id":6,"staff_name":"周八"}')
  })

  it('formats SQL with uppercase keywords and indentation', () => {
    const raw = 'select id, name from staff where id = :staffId;'
    const result = formatSql(raw)
    expect(result.error).toBeUndefined()
    expect(result.changed).toBe(true)
    expect(result.formatted).toContain('SELECT')
    expect(result.formatted).toContain('FROM')
    expect(result.formatted).toContain('WHERE')
    expect(result.formatted).toContain(':staffId')
  })
})
