/**
 * Pure PostgreSQL proposal validation against a caller-supplied metadata snapshot.
 *
 * <p>Verified static subset: one SELECT; sequential, non-recursive, read-only CTEs;
 * schema-qualified base tables, table aliases and ordinary double-quoted identifier case; uncorrelated FROM/IN/EXISTS
 * subqueries; scalar subqueries with an at-most-one-row proof; explicit ON joins and
 * cross/comma joins; explicit projections; ordinary DISTINCT; WHERE, GROUP BY on real
 * columns, HAVING, ORDER BY columns/output aliases, and non-negative literal or named
 * LIMIT/OFFSET. Every populated AST field outside this subset is rejected, including
 * inherited SELECT modifiers, CTE writes, INTO, locks, lateral/table functions, grouping
 * sets, windows, set operations, dialect hints, and recursive CTEs. Correlated subqueries
 * and stars in projection are not verified. COUNT(*) is the only supported star.
 *
 * <p>Functions are restricted to count/sum/avg/min/max/lower/upper/length/abs/round/
 * coalesce/nullif. Ordinary functions require explicit pg_catalog qualification; COALESCE
 * and NULLIF require unquoted keyword form. Other functions, schemas and
 * expression classes return UNVERIFIED diagnostics. Current JSqlParser loses the scope
 * of quoted names containing a dot, so those names are explicitly blocked; this is not
 * treated as a PostgreSQL syntax error. Ordinary double-quoted case-sensitive names work.
 *
 * <p>Output JSON is closed at every modeled object; every field is required, with null
 * representing absent itemType/defaultValue/envelope/proposal where permitted. Arbitrary
 * JSON object keys are represented as a bounded JSON string under a fixed {json: string}
 * wrapper. The decoded value must be a single object with no duplicate keys, no unsafe
 * prototype keys, and no more than 16 levels. Request examples, parameter type/default/
 * nullability/required flags, safe dot paths, exact named parameter sets, exact table
 * declarations, and ordered output names are checked. Parameter types are string,
 * integer, number, boolean, ISO date, offset datetime and UUID. Array parameters, non-null
 * response envelopes, and non-empty runtimeContract extensions remain explicitly blocked
 * until a target-runtime adapter establishes their semantics.
 *
 * <p>Object response cardinality requires LIMIT 0/1, a scalar aggregate without GROUP BY,
 * a SELECT without FROM, a proven singleton derived source, or a single-table equality
 * lookup on a single-column unique key (including a single-column primary key). A boolean
 * column metadata unique=true must mean a single-column unique constraint, not membership
 * of a composite unique key. Composite primary-key members are never treated individually
 * as unique. Join cardinality is not inferred from primary-table equality filters.
 *
 * <p>Bounds: 20 selected tables, 2000 columns, 128 KiB context, 16 KiB business logic,
 * 64 KiB model output, 100000 SQL characters (also subject to output/context byte limits),
 * 4000 lexical tokens/visited nodes, 48 SQL nesting levels, 1000 ms parser timeout,
 * and a 2000 ms analysis deadline including parsing. The lexical preflight is linear and
 * runs before parser workers are created. Unsupported/timeout conditions never pass.
 *
 * <p>This is deliberately not database execution or full PostgreSQL semantic analysis.
 * It does not prove current authorization, catalog freshness, runtime function overload or
 * custom operator/type resolution, inferred result value types, query performance, business
 * relationship correctness, or absence of one-to-many row multiplication. Output valueType
 * values are checked as contract enums, not inferred PostgreSQL result types. A successful
 * static check therefore still requires the consuming application's permission/revision/
 * runtime binding checks and its existing real test and publish flow. No model-generated
 * validation result is trusted, and this package has no database or execution tools.
 */
package com.sharedagent.sql;
