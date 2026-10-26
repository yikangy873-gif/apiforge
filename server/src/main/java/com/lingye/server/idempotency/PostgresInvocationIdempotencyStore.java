package com.lingye.server.idempotency;

import com.lingye.server.RuleException;
import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

/** A shared quota row serializes short admission/completion transactions, never business execution. */
public final class PostgresInvocationIdempotencyStore implements InvocationIdempotencyStore {
    /** Ciphertext deleted per purge transaction: large TOAST values must not hold the capacity row for long. */
    static final long PURGE_BATCH_BYTES = 32L * 1024 * 1024;
    private final DataSource source;
    private final IdempotencyLimits limits;
    private final long purgeBatchBytes;
    @FunctionalInterface private interface Operation<T> { T run(Connection connection) throws SQLException; }
    private record Budget(int maxRecords, long maxStoredBytes, int maxResponseBytes, int count, long bytes) {
        CapacityLimits capacity() { return new CapacityLimits(maxRecords, maxStoredBytes, maxResponseBytes); }
    }

    /** DataSource must have bounded acquisition/connect/socket waits; ownership remains with its caller. */
    public PostgresInvocationIdempotencyStore(DataSource source, IdempotencyLimits limits) { this(source, limits, PURGE_BATCH_BYTES); }

    PostgresInvocationIdempotencyStore(DataSource source, IdempotencyLimits limits, long purgeBatchBytes) {
        this.source = java.util.Objects.requireNonNull(source); this.limits = java.util.Objects.requireNonNull(limits);
        if (purgeBatchBytes < 1) throw new IllegalArgumentException("purge batch bytes must be positive");
        this.purgeBatchBytes = purgeBatchBytes;
        transaction(connection -> {
            try (var insert = prepare(connection, "INSERT INTO ly_invocation_idempotency_budget(id,max_records,max_stored_bytes,max_response_bytes) VALUES (1,?,?,?) ON CONFLICT (id) DO NOTHING")) {
                insert.setInt(1, limits.maxRecords()); insert.setLong(2, limits.maxStoredBytes()); insert.setInt(3, limits.maxResponseBytes()); insert.executeUpdate();
            }
            InvocationIdempotency.warnIfConfigDiffers(limits, budget(connection, false).capacity());
            return null;
        });
    }

    @Override public Claim claim(String scope, String key, String fingerprint) {
        return transaction(connection -> {
            Entry existing = read(connection, scope, key, true, budget(connection, false));
            if (existing != null) return new Claim(false, existing);
            Budget budget = budget(connection, true);
            // A peer may have committed while this connection waited on the capacity row.
            existing = read(connection, scope, key, true, budget);
            if (existing != null) return new Claim(false, existing);
            // This process may produce responses up to its own ceiling; the store must be able to keep every one of them.
            if (limits.maxResponseBytes() > budget.maxResponseBytes()) throw InvocationIdempotency.unavailable();
            long reservation = IdempotencyLimits.reservationBytes(budget.maxResponseBytes());
            if (budget.count() >= budget.maxRecords() || reservation > budget.maxStoredBytes() - budget.bytes()) throw InvocationIdempotency.capacity();
            String owner = UUID.randomUUID().toString(); long now = System.currentTimeMillis();
            try (var insert = prepare(connection, "INSERT INTO ly_invocation_idempotency(scope_hash,key_hash,fingerprint_hash,owner,state,created_at,reserved_bytes) VALUES (?,?,?,?,'unknown',?,?)")) {
                insert.setString(1, scope); insert.setString(2, key); insert.setString(3, fingerprint); insert.setObject(4, UUID.fromString(owner));
                insert.setLong(5, now); insert.setLong(6, reservation); insert.executeUpdate();
            }
            updateBudget(connection, budget.count() + 1, budget.bytes() + reservation);
            return new Claim(true, new Entry(scope, key, fingerprint, owner, "unknown", now, null, null, null, reservation));
        });
    }

    @Override public Entry lookup(String scope, String key) { return transaction(connection -> read(connection, scope, key, false, budget(connection, false))); }

    @Override public void complete(String scope, String key, String owner, int status, String cipher) {
        transaction(connection -> {
            Budget budget = budget(connection, true); Entry entry = read(connection, scope, key, false, budget);
            long actualBytes = IdempotencyLimits.RECORD_OVERHEAD + cipher.length();
            if (entry == null || !entry.owner().equals(owner) || !"unknown".equals(entry.state()) || actualBytes > entry.reservedBytes()
                    || status < 100 || status > 599) throw InvocationIdempotency.unavailable();
            try (var update = prepare(connection, "UPDATE ly_invocation_idempotency SET state='completed', completed_at=?, response_status=?, response_cipher=?, reserved_bytes=? WHERE scope_hash=? AND key_hash=? AND owner=? AND state='unknown'")) {
                update.setLong(1, System.currentTimeMillis()); update.setInt(2, status); update.setString(3, cipher); update.setLong(4, actualBytes);
                update.setString(5, scope); update.setString(6, key); update.setObject(7, UUID.fromString(owner));
                if (update.executeUpdate() != 1) throw InvocationIdempotency.unavailable();
            }
            updateBudget(connection, budget.count(), budget.bytes() - entry.reservedBytes() + actualBytes);
            return null;
        });
    }

    @Override public void release(String scope, String key, String owner) {
        transaction(connection -> {
            Budget budget = budget(connection, true); Entry entry = read(connection, scope, key, false, budget);
            if (entry == null || !entry.owner().equals(owner) || !"unknown".equals(entry.state())
                    || budget.count() < 1 || budget.bytes() < entry.reservedBytes()) throw InvocationIdempotency.unavailable();
            try (var delete = prepare(connection, "DELETE FROM ly_invocation_idempotency WHERE scope_hash=? AND key_hash=? AND owner=? AND state='unknown'")) {
                delete.setString(1, scope); delete.setString(2, key); delete.setObject(3, UUID.fromString(owner));
                if (delete.executeUpdate() != 1) throw InvocationIdempotency.unavailable();
            }
            updateBudget(connection, budget.count() - 1, budget.bytes() - entry.reservedBytes());
            return null;
        });
    }

    @Override public int purgeCompleted(long completedBefore, int limit) {
        if (limit < 1) throw new IllegalArgumentException("limit must be positive");
        return transaction(connection -> {
            // Every claim, completion and release locks the capacity row first, so the rows below cannot change meanwhile.
            Budget budget = budget(connection, true);
            var keys = new java.util.ArrayList<String[]>(); long freed = 0;
            try (var query = prepare(connection, "SELECT scope_hash,key_hash,reserved_bytes FROM ly_invocation_idempotency WHERE state='completed' AND completed_at<? ORDER BY completed_at LIMIT ?")) {
                query.setLong(1, completedBefore); query.setInt(2, limit);
                try (ResultSet rows = query.executeQuery()) {
                    while (rows.next()) {
                        long bytes = rows.getLong(3);
                        if (!keys.isEmpty() && freed + bytes > purgeBatchBytes) break;
                        keys.add(new String[]{rows.getString(1), rows.getString(2)}); freed += bytes;
                    }
                }
            }
            if (keys.isEmpty()) return 0;
            if (budget.count() < keys.size() || budget.bytes() < freed) throw InvocationIdempotency.unavailable();
            try (var delete = prepare(connection, "DELETE FROM ly_invocation_idempotency WHERE scope_hash=? AND key_hash=? AND state='completed' AND completed_at<?")) {
                for (String[] key : keys) { delete.setString(1, key[0]); delete.setString(2, key[1]); delete.setLong(3, completedBefore); delete.addBatch(); }
                for (int deleted : delete.executeBatch()) if (deleted != 1) throw InvocationIdempotency.unavailable();
            }
            updateBudget(connection, budget.count() - keys.size(), budget.bytes() - freed);
            return keys.size();
        });
    }

    @Override public Usage usage() {
        return transaction(connection -> {
            Budget budget = budget(connection, false);
            try (var query = prepare(connection, "SELECT (SELECT count(*) FROM ly_invocation_idempotency WHERE state='unknown'),"
                    + "(SELECT min(created_at) FROM ly_invocation_idempotency WHERE state='unknown'),"
                    + "(SELECT min(completed_at) FROM ly_invocation_idempotency WHERE state='completed')"); ResultSet rows = query.executeQuery()) {
                rows.next();
                return new Usage(budget.count(), budget.bytes(), rows.getInt(1), rows.getObject(2, Long.class), rows.getObject(3, Long.class), budget.capacity());
            }
        });
    }

    @Override public Resolution resolveUnknown(String scope, String key, long createdAt, int status, String cipher) {
        return transaction(connection -> {
            Budget budget = budget(connection, true); Entry entry = read(connection, scope, key, false, budget);
            if (entry == null) return Resolution.MISSING;
            if (!"unknown".equals(entry.state())) return Resolution.NOT_UNKNOWN;
            if (entry.createdAt() != createdAt) return Resolution.CHANGED;
            if (cipher == null) {
                if (budget.count() < 1 || budget.bytes() < entry.reservedBytes()) throw InvocationIdempotency.unavailable();
                try (var delete = prepare(connection, "DELETE FROM ly_invocation_idempotency WHERE scope_hash=? AND key_hash=? AND state='unknown' AND created_at=?")) {
                    delete.setString(1, scope); delete.setString(2, key); delete.setLong(3, createdAt);
                    if (delete.executeUpdate() != 1) throw InvocationIdempotency.unavailable();
                }
                updateBudget(connection, budget.count() - 1, budget.bytes() - entry.reservedBytes());
                return Resolution.RESOLVED;
            }
            long actualBytes = IdempotencyLimits.RECORD_OVERHEAD + cipher.length();
            if (actualBytes > entry.reservedBytes() || status < 100 || status > 599) throw InvocationIdempotency.unavailable();
            try (var update = prepare(connection, "UPDATE ly_invocation_idempotency SET state='completed', completed_at=?, response_status=?, response_cipher=?, reserved_bytes=? WHERE scope_hash=? AND key_hash=? AND state='unknown' AND created_at=?")) {
                update.setLong(1, System.currentTimeMillis()); update.setInt(2, status); update.setString(3, cipher); update.setLong(4, actualBytes);
                update.setString(5, scope); update.setString(6, key); update.setLong(7, createdAt);
                if (update.executeUpdate() != 1) throw InvocationIdempotency.unavailable();
            }
            updateBudget(connection, budget.count(), budget.bytes() - entry.reservedBytes() + actualBytes);
            return Resolution.RESOLVED;
        });
    }

    @Override public CapacityLimits reconfigure(CapacityLimits next) {
        return transaction(connection -> {
            Budget budget = budget(connection, true);
            InvocationIdempotency.checkCapacityChange(budget.capacity(), budget.count(), budget.bytes(), next);
            try (var update = prepare(connection, "UPDATE ly_invocation_idempotency_budget SET max_records=?,max_stored_bytes=?,max_response_bytes=? WHERE id=1")) {
                update.setInt(1, next.maxRecords()); update.setLong(2, next.maxStoredBytes()); update.setInt(3, next.maxResponseBytes());
                if (update.executeUpdate() != 1) throw InvocationIdempotency.unavailable();
            }
            return budget.capacity();
        });
    }

    /** True once the capacity row exists, i.e. some process opened the store (keyed call or key status lookup); never creates it. */
    public static boolean initialized(DataSource source) {
        try (Connection connection = source.getConnection(); var query = connection.prepareStatement("SELECT 1 FROM ly_invocation_idempotency_budget WHERE id=1")) {
            query.setQueryTimeout(3);
            try (ResultSet rows = query.executeQuery()) { return rows.next(); }
        } catch (SQLException error) { throw InvocationIdempotency.unavailable(); }
    }

    private Budget budget(Connection connection, boolean lock) throws SQLException {
        try (var query = prepare(connection, "SELECT max_records,max_stored_bytes,max_response_bytes,record_count,reserved_bytes FROM ly_invocation_idempotency_budget WHERE id=1" + (lock ? " FOR UPDATE" : "")); var rows = query.executeQuery()) {
            if (!rows.next() || !IdempotencyLimits.validCapacity(rows.getInt(1), rows.getLong(2), rows.getInt(3))) throw InvocationIdempotency.unavailable();
            return new Budget(rows.getInt(1), rows.getLong(2), rows.getInt(3), rows.getInt(4), rows.getLong(5));
        }
    }

    private void updateBudget(Connection connection, int count, long bytes) throws SQLException {
        try (var update = prepare(connection, "UPDATE ly_invocation_idempotency_budget SET record_count=?,reserved_bytes=? WHERE id=1")) {
            update.setInt(1, count); update.setLong(2, bytes);
            if (update.executeUpdate() != 1) throw InvocationIdempotency.unavailable();
        }
    }

    /** Records never exceed the persisted response ceiling: it only grows, so older claims reserved less. */
    private Entry read(Connection connection, String scope, String key, boolean includeResponse, Budget budget) throws SQLException {
        String cipherColumn = includeResponse ? "response_cipher" : "NULL::text";
        try (var query = prepare(connection, "SELECT fingerprint_hash,owner::text,state,created_at,completed_at,response_status," + cipherColumn + ",reserved_bytes FROM ly_invocation_idempotency WHERE scope_hash=? AND key_hash=?")) {
            query.setString(1, scope); query.setString(2, key);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) return null;
                String state = rows.getString(3); Long completed = rows.getObject(5, Long.class); Integer status = rows.getObject(6, Integer.class);
                String cipher = rows.getString(7); long reserved = rows.getLong(8);
                if (reserved < IdempotencyLimits.RECORD_OVERHEAD || reserved > IdempotencyLimits.reservationBytes(budget.maxResponseBytes())
                        || (includeResponse && cipher != null && cipher.length() > IdempotencyLimits.cipherBytes(budget.maxResponseBytes()))) throw InvocationIdempotency.unavailable();
                return new Entry(scope, key, rows.getString(1), rows.getString(2), state, rows.getLong(4), completed, status, cipher, reserved);
            }
        }
    }

    private PreparedStatement prepare(Connection connection, String sql) throws SQLException {
        PreparedStatement query = connection.prepareStatement(sql); query.setQueryTimeout(2 + (limits.lockTimeoutMillis() / 1000)); return query;
    }

    private <T> T transaction(Operation<T> operation) {
        try (Connection connection = source.getConnection()) {
            connection.setAutoCommit(false);
            try {
                try (var statement = connection.createStatement()) {
                    statement.setQueryTimeout(2 + limits.lockTimeoutMillis() / 1000);
                    statement.execute("SET LOCAL lock_timeout = '" + limits.lockTimeoutMillis() + "ms'");
                    statement.execute("SET LOCAL statement_timeout = '" + (limits.lockTimeoutMillis() + 1000) + "ms'");
                    statement.execute("SET LOCAL idle_in_transaction_session_timeout = '3000ms'");
                    statement.execute("SET LOCAL synchronous_commit = on");
                }
                T result = operation.run(connection);
                connection.commit(); // The supplier is admitted only after this durable commit returns.
                return result;
            } catch (SQLException | RuntimeException error) {
                try { connection.rollback(); } catch (SQLException ignored) { }
                throw error;
            }
        } catch (RuleException error) { throw error; }
        catch (SQLException | RuntimeException error) { throw InvocationIdempotency.unavailable(); }
    }
}
