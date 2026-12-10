package dev.tonpayout.queue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import dev.tonpayout.chain.AmountText;
import dev.tonpayout.chain.MessageHashes;
import dev.tonpayout.json.Json;
import dev.tonpayout.metrics.EngineMetrics;
import dev.tonpayout.notify.WebhookRetry;

public final class PayoutStore implements AutoCloseable {
    private static final int BUSY_TIMEOUT_MS = 5_000;
    private static final int PING_TIMEOUT_MS = 500;

    /** Serialized writes. Status, idempotency and health use {@link #reader()} instead. */
    private final Connection connection;
    private final Path databasePath;
    private final ThreadLocal<Connection> readers = new ThreadLocal<>();
    private final List<Connection> readerConnections = new ArrayList<>();
    private volatile boolean closed;
    private boolean recordWebhooks;

    public PayoutStore(Path database) throws SQLException {
        databasePath = database.toAbsolutePath();
        try {
            Path parent = databasePath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
        } catch (java.io.IOException e) {
            throw new SQLException("cannot create database directory", e);
        }
        connection = DriverManager.getConnection("jdbc:sqlite:" + databasePath);
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA auto_vacuum=INCREMENTAL");
            statement.execute("PRAGMA journal_mode=WAL");
            statement.execute("PRAGMA synchronous=FULL");
            statement.execute("PRAGMA foreign_keys=ON");
            statement.execute("PRAGMA busy_timeout=" + BUSY_TIMEOUT_MS);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS batches (
                        id TEXT PRIMARY KEY,
                        status TEXT NOT NULL,
                        total INTEGER NOT NULL,
                        tx_hash TEXT,
                        error TEXT,
                        created_at INTEGER NOT NULL,
                        updated_at INTEGER NOT NULL
                    )
                    """);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS transfers (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        batch_id TEXT NOT NULL REFERENCES batches(id),
                        destination TEXT NOT NULL,
                        amount_nano TEXT NOT NULL,
                        comment TEXT,
                        status TEXT NOT NULL,
                        bounceable INTEGER NOT NULL DEFAULT 0,
                        currency TEXT NOT NULL DEFAULT 'TON'
                    )
                    """);
            statement.execute("CREATE INDEX IF NOT EXISTS idx_transfers_batch ON transfers(batch_id)");
            statement.execute("CREATE INDEX IF NOT EXISTS idx_transfers_status ON transfers(status)");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS webhook_events (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        batch_id TEXT NOT NULL,
                        payload TEXT NOT NULL,
                        attempts INTEGER NOT NULL,
                        next_retry_at INTEGER NOT NULL,
                        status TEXT NOT NULL
                    )
                    """);
            statement.execute(
                    "CREATE INDEX IF NOT EXISTS idx_webhook_due ON webhook_events(status, next_retry_at)");
        }
        addColumn("confirm_checks", "INTEGER NOT NULL DEFAULT 0");
        addColumn("idempotency_key", "TEXT");
        addColumn("request_hash", "TEXT");
        addColumn("sent_at", "INTEGER");
        addTransferColumn("transfers", "bounceable", "INTEGER NOT NULL DEFAULT 0");
        addTransferColumn("transfers", "currency", "TEXT NOT NULL DEFAULT 'TON'");
        try (Statement statement = connection.createStatement()) {
            statement.execute("UPDATE batches SET sent_at = updated_at WHERE sent_at IS NULL AND status = 'sent'");
            statement.execute(
                    "CREATE UNIQUE INDEX IF NOT EXISTS idx_batches_idempotency ON batches(idempotency_key)");
            statement.execute("CREATE INDEX IF NOT EXISTS idx_batches_updated ON batches(updated_at)");
        }
        prepareArchive(archivePath(databasePath));
        attachArchive(connection, true);
        addTransferColumn("archive.transfers", "bounceable", "INTEGER NOT NULL DEFAULT 0");
        addTransferColumn("archive.transfers", "currency", "TEXT NOT NULL DEFAULT 'TON'");
    }

    /**
     * One SQLite connection per calling thread. WAL lets these reads run while a write
     * holds {@code connection}. A connection itself is not safe to share across threads.
     */
    private Connection reader() throws SQLException {
        Connection existing = readers.get();
        if (existing != null && !existing.isClosed()) {
            return existing;
        }
        synchronized (readerConnections) {
            if (closed) {
                throw new SQLException("store is closed");
            }
            Connection opened = openReader();
            readers.set(opened);
            readerConnections.add(opened);
            return opened;
        }
    }

    private Connection openReader() throws SQLException {
        Connection reading = DriverManager.getConnection("jdbc:sqlite:" + databasePath);
        try {
            try (Statement statement = reading.createStatement()) {
                statement.execute("PRAGMA busy_timeout=" + BUSY_TIMEOUT_MS);
            }
            attachArchive(reading, false);
            try (Statement statement = reading.createStatement()) {
                statement.execute("PRAGMA query_only=ON");
            }
            return reading;
        } catch (SQLException e) {
            try {
                reading.close();
            } catch (SQLException closeError) {
                e.addSuppressed(closeError);
            }
            throw e;
        }
    }

    public synchronized List<QueuedTransfer> insertQueued(String batchId, String idempotencyKey,
            String requestHash, List<Transfer> transfers) throws SQLException {
        if (idempotencyKey != null && !idempotencyKey.isBlank() && archivedKey(idempotencyKey)) {
            throw new DuplicateIdempotencyKey();
        }
        long now = System.currentTimeMillis();
        connection.setAutoCommit(false);
        try {
            try (PreparedStatement batch = connection.prepareStatement(
                    "INSERT INTO batches(id, status, total, tx_hash, error, created_at, updated_at, idempotency_key, request_hash) "
                            + "VALUES (?, 'queued', ?, NULL, NULL, ?, ?, ?, ?)")) {
                batch.setString(1, batchId);
                batch.setInt(2, transfers.size());
                batch.setLong(3, now);
                batch.setLong(4, now);
                batch.setString(5, idempotencyKey);
                batch.setString(6, requestHash);
                batch.executeUpdate();
            }
            List<QueuedTransfer> stored = new ArrayList<>(transfers.size());
            try (PreparedStatement row = connection.prepareStatement(
                    "INSERT INTO transfers(batch_id, destination, amount_nano, comment, status, bounceable, currency) "
                            + "VALUES (?, ?, ?, ?, 'queued', ?, ?)",
                    Statement.RETURN_GENERATED_KEYS)) {
                for (Transfer transfer : transfers) {
                    row.setString(1, batchId);
                    row.setString(2, transfer.to());
                    row.setString(3, transfer.amountNano());
                    row.setString(4, transfer.comment());
                    row.setInt(5, transfer.bounceable() ? 1 : 0);
                    row.setString(6, transfer.currency());
                    row.executeUpdate();
                    try (ResultSet keys = row.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new SQLException("transfer id was not generated");
                        }
                        stored.add(new QueuedTransfer(keys.getLong(1), batchId, transfer));
                    }
                }
            }
            connection.commit();
            return stored;
        } catch (SQLException e) {
            connection.rollback();
            if (isIdempotencyConstraint(e)) {
                throw new DuplicateIdempotencyKey();
            }
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    public IdempotentHit findIdempotent(String idempotencyKey) throws SQLException {
        Connection reading = reader();
        IdempotentHit live = readIdempotent(reading, "batches", idempotencyKey);
        return live != null ? live : readIdempotent(reading, "archive.batches", idempotencyKey);
    }

    private static boolean isIdempotencyConstraint(SQLException error) {
        String message = error.getMessage() == null ? "" : error.getMessage().toLowerCase();
        return error.getErrorCode() == 19 && message.contains("idempotency");
    }

    public synchronized List<QueuedTransfer> loadQueued() throws SQLException {
        String sql = """
                SELECT t.id, t.batch_id, t.destination, t.amount_nano, t.comment, t.bounceable, t.currency
                FROM transfers t
                JOIN batches b ON b.id = t.batch_id
                WHERE t.status = 'queued' AND b.status IN ('queued', 'sending', 'paused')
                ORDER BY t.id
                """;
        List<QueuedTransfer> rows = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(sql)) {
            while (result.next()) {
                rows.add(new QueuedTransfer(
                        result.getLong(1),
                        result.getString(2),
                        new Transfer(result.getString(3), result.getString(4), result.getString(5),
                                result.getInt(6) != 0, result.getString(7))));
            }
        }
        return rows;
    }

    public synchronized int countSending() throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT COUNT(*) FROM transfers WHERE status = 'sending'")) {
            return result.next() ? result.getInt(1) : 0;
        }
    }

    public Map<String, Object> batchStatus(String batchId) throws SQLException {
        Connection reading = reader();
        Map<String, Object> live = readBatch(reading, "batches", batchId);
        String transferTable = "transfers";
        if (live == null) {
            live = readBatch(reading, "archive.batches", batchId);
            transferTable = "archive.transfers";
        }
        if (live == null) {
            return null;
        }
        live.put("transfers", transferRows(reading, transferTable, batchId));
        return live;
    }

    public int countQueued() throws SQLException {
        try (Statement statement = reader().createStatement();
             ResultSet result = statement.executeQuery(
                     "SELECT COUNT(*) FROM transfers WHERE status = 'queued'")) {
            return result.next() ? result.getInt(1) : 0;
        }
    }

    public synchronized boolean isFailed(String batchId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT status FROM batches WHERE id = ?")) {
            statement.setString(1, batchId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() && "failed".equals(result.getString(1));
            }
        }
    }

    /**
     * @return true when the batch moves into pause, false when it was already paused,
     *         is already sending, or is finished.
     *         A {@code sending} batch is left alone: its transfers may already be in flight,
     *         and moving the batch to {@code paused} would hide it from {@code SendingRecovery}.
     */
    public synchronized boolean markPaused(String batchId, String error) throws SQLException {
        String status;
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT status FROM batches WHERE id = ?")) {
            statement.setString(1, batchId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    return false;
                }
                status = result.getString(1);
            }
        }
        if ("failed".equals(status) || "sent".equals(status) || "confirmed".equals(status)
                || "sending".equals(status)) {
            return false;
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE batches SET status = 'paused', error = ?, updated_at = ? WHERE id = ?")) {
            statement.setString(1, error);
            statement.setLong(2, System.currentTimeMillis());
            statement.setString(3, batchId);
            statement.executeUpdate();
        }
        return !"paused".equals(status);
    }

    public synchronized void markSending(List<Long> transferIds) throws SQLException {
        if (transferIds.isEmpty()) {
            return;
        }
        connection.setAutoCommit(false);
        try {
            updateTransferStatus(transferIds, "sending");
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE batches SET status = 'sending', error = NULL, updated_at = ? "
                            + "WHERE status IN ('queued', 'paused') AND id IN (SELECT batch_id FROM transfers WHERE id IN ("
                            + placeholders(transferIds.size()) + "))")) {
                statement.setLong(1, System.currentTimeMillis());
                bindIds(statement, 2, transferIds);
                statement.executeUpdate();
            }
            connection.commit();
        } catch (SQLException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    public synchronized BatchOutcome markSent(String batchId, List<Long> transferIds, String txHash) throws SQLException {
        connection.setAutoCommit(false);
        try {
            updateTransferStatus(transferIds, "sent");
            String merged = mergeHash(selectHash(batchId), txHash);
            int open = countOpen(batchId);
            String status = open == 0 ? "sent" : "sending";
            long now = System.currentTimeMillis();
            String sql = open == 0
                    ? "UPDATE batches SET status = ?, tx_hash = ?, updated_at = ?, sent_at = ?, confirm_checks = 0 WHERE id = ?"
                    : "UPDATE batches SET status = ?, tx_hash = ?, updated_at = ?, sent_at = ? WHERE id = ?";
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, status);
                statement.setString(2, merged);
                statement.setLong(3, now);
                statement.setLong(4, now);
                statement.setString(5, batchId);
                statement.executeUpdate();
            }
            connection.commit();
            return outcome(batchId, open == 0);
        } catch (SQLException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    public synchronized void rememberHash(Collection<String> batchIds, String txHash) throws SQLException {
        if (batchIds.isEmpty() || txHash == null || txHash.isBlank()) {
            throw new SQLException("message hash was not stored");
        }
        connection.setAutoCommit(false);
        try {
            long now = System.currentTimeMillis();
            for (String batchId : batchIds) {
                try (PreparedStatement statement = connection.prepareStatement(
                        "UPDATE batches SET tx_hash = ?, updated_at = ? WHERE id = ? AND status = 'sending'")) {
                    statement.setString(1, mergeHash(selectHash(batchId), txHash));
                    statement.setLong(2, now);
                    statement.setString(3, batchId);
                    if (statement.executeUpdate() != 1) {
                        throw new SQLException("batch was not sending when the message hash was stored: " + batchId);
                    }
                }
            }
            connection.commit();
        } catch (SQLException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    private static String mergeHash(String existing, String txHash) {
        if (txHash == null || txHash.isBlank()) {
            return existing;
        }
        if (existing == null || existing.isBlank()) {
            return txHash;
        }
        String needle = MessageHashes.normalize(txHash);
        for (String part : MessageHashes.split(existing)) {
            if (needle.equals(MessageHashes.normalize(part))) {
                return existing;
            }
        }
        return existing + "," + txHash;
    }

    public synchronized BatchOutcome markFailed(String batchId, String error) throws SQLException {
        connection.setAutoCommit(false);
        try {
            boolean alreadyFailed = isFailedInTransaction(batchId);
            try (PreparedStatement transfers = connection.prepareStatement(
                    "UPDATE transfers SET status = 'failed' WHERE batch_id = ? AND status IN ('queued', 'sending')")) {
                transfers.setString(1, batchId);
                transfers.executeUpdate();
            }
            try (PreparedStatement batch = connection.prepareStatement(
                    "UPDATE batches SET status = 'failed', error = ?, updated_at = ? WHERE id = ?")) {
                batch.setString(1, error);
                batch.setLong(2, System.currentTimeMillis());
                batch.setString(3, batchId);
                batch.executeUpdate();
            }
            return finish(batchId, !alreadyFailed);
        } catch (SQLException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    public synchronized List<SentBatch> sentBefore(long updatedAt) throws SQLException {
        List<SentBatch> rows = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT id, total, tx_hash, confirm_checks, sent_at, created_at "
                        + "FROM batches WHERE status = 'sent' AND updated_at <= ?")) {
            statement.setLong(1, updatedAt);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    rows.add(new SentBatch(
                            result.getString(1),
                            result.getInt(2),
                            result.getString(3),
                            result.getInt(4),
                            result.getLong(5),
                            result.getLong(6)));
                }
            }
        }
        return rows;
    }

    public synchronized List<StuckSending> staleSending(long updatedBefore) throws SQLException {
        List<StuckSending> rows = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT id, total, tx_hash, updated_at FROM batches WHERE status = 'sending' AND updated_at <= ?")) {
            statement.setLong(1, updatedBefore);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    String batchId = result.getString(1);
                    int[] counts = transferCounts(batchId);
                    if (counts[0] == 0 || counts[2] > 0) {
                        continue;
                    }
                    rows.add(new StuckSending(
                            batchId, result.getInt(2), result.getString(3), counts[0], counts[1], result.getLong(4)));
                }
            }
        }
        return rows;
    }

    public synchronized BatchOutcome recoverConfirmed(String batchId) throws SQLException {
        connection.setAutoCommit(false);
        try {
            int changed;
            try (PreparedStatement batch = connection.prepareStatement(
                    "UPDATE batches SET status = 'confirmed', updated_at = ? WHERE id = ? AND status = 'sending'")) {
                batch.setLong(1, System.currentTimeMillis());
                batch.setString(2, batchId);
                changed = batch.executeUpdate();
            }
            try (PreparedStatement transfers = connection.prepareStatement(
                    "UPDATE transfers SET status = 'confirmed' WHERE batch_id = ? AND status = 'sending'")) {
                transfers.setString(1, batchId);
                transfers.executeUpdate();
            }
            return finish(batchId, changed > 0);
        } catch (SQLException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    public synchronized BatchOutcome recoverFailed(String batchId, String error) throws SQLException {
        connection.setAutoCommit(false);
        try {
            int changed;
            try (PreparedStatement batch = connection.prepareStatement(
                    "UPDATE batches SET status = 'failed', error = ?, updated_at = ? WHERE id = ? AND status = 'sending'")) {
                batch.setString(1, error);
                batch.setLong(2, System.currentTimeMillis());
                batch.setString(3, batchId);
                changed = batch.executeUpdate();
            }
            try (PreparedStatement transfers = connection.prepareStatement(
                    "UPDATE transfers SET status = 'failed' WHERE batch_id = ? AND status = 'sending'")) {
                transfers.setString(1, batchId);
                transfers.executeUpdate();
            }
            return finish(batchId, changed > 0);
        } catch (SQLException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    private int[] transferCounts(String batchId) throws SQLException {
        int sending = 0;
        int sent = 0;
        int queued = 0;
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT status, COUNT(*) FROM transfers WHERE batch_id = ? GROUP BY status")) {
            statement.setString(1, batchId);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    String status = result.getString(1);
                    int count = result.getInt(2);
                    if ("sending".equals(status)) {
                        sending = count;
                    } else if ("sent".equals(status)) {
                        sent = count;
                    } else if ("queued".equals(status)) {
                        queued = count;
                    }
                }
            }
        }
        return new int[] {sending, sent, queued};
    }

    public synchronized BatchOutcome markConfirmed(String batchId) throws SQLException {
        connection.setAutoCommit(false);
        try {
            int changed;
            try (PreparedStatement batch = connection.prepareStatement(
                    "UPDATE batches SET status = 'confirmed', updated_at = ? WHERE id = ? AND status = 'sent'")) {
                batch.setLong(1, System.currentTimeMillis());
                batch.setString(2, batchId);
                changed = batch.executeUpdate();
            }
            try (PreparedStatement transfers = connection.prepareStatement(
                    "UPDATE transfers SET status = 'confirmed' WHERE batch_id = ? AND status = 'sent'")) {
                transfers.setString(1, batchId);
                transfers.executeUpdate();
            }
            return finish(batchId, changed > 0);
        } catch (SQLException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    public synchronized void delayConfirmation(String batchId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE batches SET updated_at = ? WHERE id = ? AND status = 'sent'")) {
            statement.setLong(1, System.currentTimeMillis());
            statement.setString(2, batchId);
            statement.executeUpdate();
        }
    }

    public synchronized int noteConfirmationMiss(String batchId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE batches SET confirm_checks = confirm_checks + 1, updated_at = ? WHERE id = ? AND status = 'sent'")) {
            statement.setLong(1, System.currentTimeMillis());
            statement.setString(2, batchId);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT confirm_checks FROM batches WHERE id = ?")) {
            statement.setString(1, batchId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getInt(1) : 0;
            }
        }
    }

    public synchronized BatchOutcome markNotInBlock(String batchId, String error) throws SQLException {
        connection.setAutoCommit(false);
        try {
            int changed;
            try (PreparedStatement batch = connection.prepareStatement(
                    "UPDATE batches SET status = 'failed', error = ?, updated_at = ? WHERE id = ? AND status = 'sent'")) {
                batch.setString(1, error);
                batch.setLong(2, System.currentTimeMillis());
                batch.setString(3, batchId);
                changed = batch.executeUpdate();
            }
            try (PreparedStatement transfers = connection.prepareStatement(
                    "UPDATE transfers SET status = 'failed' WHERE batch_id = ? AND status = 'sent'")) {
                transfers.setString(1, batchId);
                transfers.executeUpdate();
            }
            return finish(batchId, changed > 0);
        } catch (SQLException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    /**
     * When enabled, {@code confirmed} and {@code failed} are inserted into {@code webhook_events}
     * before the status transaction commits.
     */
    public synchronized void recordWebhooks(boolean enabled) {
        recordWebhooks = enabled;
    }

    public synchronized List<WebhookEvent> claimDueWebhooks(long now, int limit) throws SQLException {
        int bounded = Math.min(100, Math.max(1, limit));
        List<WebhookEvent> due = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT id, batch_id, payload, attempts FROM webhook_events "
                        + "WHERE status = 'pending' AND next_retry_at <= ? ORDER BY id LIMIT ?")) {
            statement.setLong(1, now);
            statement.setInt(2, bounded);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    due.add(new WebhookEvent(
                            result.getLong(1), result.getString(2), result.getString(3), result.getInt(4)));
                }
            }
        }
        if (due.isEmpty()) {
            return due;
        }
        connection.setAutoCommit(false);
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE webhook_events SET attempts = ?, next_retry_at = ? WHERE id = ? AND status = 'pending'")) {
            for (int i = 0; i < due.size(); i++) {
                WebhookEvent event = due.get(i);
                int attempts = event.attempts() + 1;
                update.setInt(1, attempts);
                update.setLong(2, now + WebhookRetry.delayMs(attempts));
                update.setLong(3, event.id());
                if (update.executeUpdate() != 1) {
                    throw new SQLException("webhook event was not pending: " + event.id());
                }
                due.set(i, new WebhookEvent(event.id(), event.batchId(), event.payload(), attempts));
            }
            connection.commit();
        } catch (SQLException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
        return due;
    }

    public synchronized void markWebhookDelivered(long id) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE webhook_events SET status = 'delivered' WHERE id = ? AND status = 'pending'")) {
            statement.setLong(1, id);
            statement.executeUpdate();
        }
    }

    @Override
    public synchronized void close() throws SQLException {
        closed = true;
        SQLException failure = null;
        synchronized (readerConnections) {
            for (Connection reading : readerConnections) {
                try {
                    reading.close();
                } catch (SQLException e) {
                    failure = e;
                }
            }
            readerConnections.clear();
        }
        readers.remove();
        try {
            connection.close();
        } catch (SQLException e) {
            if (failure == null) {
                failure = e;
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    public void ping() throws SQLException {
        if (closed) {
            throw new SQLException("store is closed");
        }
        try (Connection reading = DriverManager.getConnection("jdbc:sqlite:" + databasePath);
                Statement statement = reading.createStatement()) {
            statement.execute("PRAGMA busy_timeout=" + PING_TIMEOUT_MS);
            try (ResultSet result = statement.executeQuery("SELECT 1")) {
                if (!result.next() || result.getInt(1) != 1) {
                    throw new SQLException("database ping failed");
                }
            }
        }
    }

    public synchronized int archiveTerminal(long updatedBefore, int limit) throws SQLException {
        if (limit < 1 || limit > 500) {
            throw new IllegalArgumentException("archive limit out of range");
        }
        List<String> ids = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT id FROM batches WHERE status IN ('confirmed', 'failed') AND updated_at <= ? "
                        + "ORDER BY updated_at LIMIT ?")) {
            statement.setLong(1, updatedBefore);
            statement.setInt(2, limit);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    ids.add(result.getString(1));
                }
            }
        }
        if (ids.isEmpty()) {
            return 0;
        }
        long now = System.currentTimeMillis();
        String in = placeholders(ids.size());
        connection.setAutoCommit(false);
        try {
            try (PreparedStatement batches = connection.prepareStatement(
                    "INSERT INTO archive.batches(id, status, total, tx_hash, error, created_at, updated_at, "
                            + "confirm_checks, idempotency_key, request_hash, archived_at) "
                            + "SELECT id, status, total, tx_hash, error, created_at, updated_at, confirm_checks, "
                            + "idempotency_key, request_hash, ? FROM batches "
                            + "WHERE updated_at <= ? AND status IN ('confirmed', 'failed') AND id IN (" + in + ")")) {
                batches.setLong(1, now);
                batches.setLong(2, updatedBefore);
                bindStrings(batches, 3, ids);
                batches.executeUpdate();
            }
            try (PreparedStatement transfers = connection.prepareStatement(
                    "INSERT INTO archive.transfers(id, batch_id, destination, amount_nano, comment, status, bounceable, currency, archived_at) "
                            + "SELECT t.id, t.batch_id, t.destination, t.amount_nano, t.comment, t.status, t.bounceable, t.currency, ? "
                            + "FROM transfers t WHERE t.batch_id IN ("
                            + "SELECT id FROM archive.batches WHERE archived_at = ? AND id IN (" + in + "))")) {
                transfers.setLong(1, now);
                transfers.setLong(2, now);
                bindStrings(transfers, 3, ids);
                transfers.executeUpdate();
            }
            try (PreparedStatement deleteTransfers = connection.prepareStatement(
                    "DELETE FROM transfers WHERE batch_id IN ("
                            + "SELECT id FROM archive.batches WHERE archived_at = ? AND id IN (" + in + "))")) {
                deleteTransfers.setLong(1, now);
                bindStrings(deleteTransfers, 2, ids);
                deleteTransfers.executeUpdate();
            }
            int deleted;
            try (PreparedStatement deleteBatches = connection.prepareStatement(
                    "DELETE FROM batches WHERE updated_at <= ? AND status IN ('confirmed', 'failed') AND id IN ("
                            + "SELECT id FROM archive.batches WHERE archived_at = ? AND id IN (" + in + "))")) {
                deleteBatches.setLong(1, updatedBefore);
                deleteBatches.setLong(2, now);
                bindStrings(deleteBatches, 3, ids);
                deleted = deleteBatches.executeUpdate();
            }
            try (PreparedStatement deleteEvents = connection.prepareStatement(
                    "DELETE FROM webhook_events WHERE status = 'delivered' AND batch_id IN (" + in + ")")) {
                bindStrings(deleteEvents, 1, ids);
                deleteEvents.executeUpdate();
            }
            connection.commit();
            return deleted;
        } catch (SQLException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    public synchronized void reclaim() throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA incremental_vacuum(128)");
        }
    }

    public static Path archivePath(Path database) {
        Path absolute = database.toAbsolutePath();
        String name = absolute.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String archiveName = dot > 0
                ? name.substring(0, dot) + "-archive" + name.substring(dot)
                : name + "-archive";
        Path parent = absolute.getParent();
        return parent == null ? Path.of(archiveName) : parent.resolve(archiveName);
    }

    private BatchOutcome finish(String batchId, boolean terminal) throws SQLException {
        BatchOutcome result = outcome(batchId, terminal);
        long createdAt = 0;
        if (result.terminal() && "confirmed".equals(result.status())) {
            createdAt = createdAt(batchId);
        }
        if (recordWebhooks && result.terminal()
                && ("confirmed".equals(result.status()) || "failed".equals(result.status()))) {
            insertWebhook(result);
        }
        connection.commit();
        if (createdAt > 0) {
            EngineMetrics.instance().observedBlock(System.currentTimeMillis() - createdAt);
        }
        return result;
    }

    private long createdAt(String batchId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT created_at FROM batches WHERE id = ?")) {
            statement.setString(1, batchId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getLong(1) : 0;
            }
        }
    }

    private void insertWebhook(BatchOutcome outcome) throws SQLException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("batchId", outcome.batchId());
        body.put("status", outcome.status());
        body.put("count", outcome.count());
        body.put("txHash", outcome.txHash());
        body.put("error", outcome.error());
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO webhook_events(batch_id, payload, attempts, next_retry_at, status) "
                        + "VALUES (?, ?, 0, ?, 'pending')")) {
            statement.setString(1, outcome.batchId());
            statement.setString(2, Json.stringify(body));
            statement.setLong(3, System.currentTimeMillis());
            statement.executeUpdate();
        }
    }

    private BatchOutcome outcome(String batchId, boolean terminal) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT status, total, tx_hash, error FROM batches WHERE id = ?")) {
            statement.setString(1, batchId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new SQLException("batch not found: " + batchId);
                }
                return new BatchOutcome(
                        batchId,
                        result.getString(1),
                        result.getInt(2),
                        result.getString(3),
                        result.getString(4),
                        terminal);
            }
        }
    }

    private boolean isFailedInTransaction(String batchId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT status FROM batches WHERE id = ?")) {
            statement.setString(1, batchId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() && "failed".equals(result.getString(1));
            }
        }
    }

    private String selectHash(String batchId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT tx_hash FROM batches WHERE id = ?")) {
            statement.setString(1, batchId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getString(1) : null;
            }
        }
    }

    private int countOpen(String batchId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT COUNT(*) FROM transfers WHERE batch_id = ? AND status IN ('queued', 'sending')")) {
            statement.setString(1, batchId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getInt(1) : 0;
            }
        }
    }

    private void updateTransferStatus(List<Long> transferIds, String status) throws SQLException {
        if (transferIds.isEmpty()) {
            return;
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE transfers SET status = ? WHERE id IN (" + placeholders(transferIds.size()) + ")")) {
            statement.setString(1, status);
            bindIds(statement, 2, transferIds);
            statement.executeUpdate();
        }
    }

    private static String placeholders(int count) {
        StringBuilder sql = new StringBuilder();
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                sql.append(',');
            }
            sql.append('?');
        }
        return sql.toString();
    }

    private static void bindIds(PreparedStatement statement, int firstIndex, List<Long> transferIds) throws SQLException {
        for (int i = 0; i < transferIds.size(); i++) {
            statement.setLong(firstIndex + i, transferIds.get(i));
        }
    }

    private static void bindStrings(PreparedStatement statement, int firstIndex, List<String> values) throws SQLException {
        for (int i = 0; i < values.size(); i++) {
            statement.setString(firstIndex + i, values.get(i));
        }
    }

    private void attachArchive(Connection target, boolean configure) throws SQLException {
        String sqlPath = archivePath(databasePath).toString().replace("'", "''");
        try (Statement statement = target.createStatement()) {
            statement.execute("ATTACH DATABASE '" + sqlPath + "' AS archive");
            if (configure) {
                statement.execute("PRAGMA archive.journal_mode=WAL");
                statement.execute("PRAGMA archive.synchronous=FULL");
            }
        }
    }

    /**
     * Tables and indexes are created on a connection whose main database is the archive file.
     * Creating them through ATTACH can bind {@code batches} to the hot database instead.
     */
    private static void prepareArchive(Path archive) throws SQLException {
        try (Connection archiveConnection = DriverManager.getConnection("jdbc:sqlite:" + archive.toAbsolutePath());
             Statement statement = archiveConnection.createStatement()) {
            statement.execute("PRAGMA journal_mode=WAL");
            statement.execute("PRAGMA synchronous=FULL");
            statement.execute("PRAGMA busy_timeout=" + BUSY_TIMEOUT_MS);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS batches (
                        id TEXT PRIMARY KEY,
                        status TEXT NOT NULL,
                        total INTEGER NOT NULL,
                        tx_hash TEXT,
                        error TEXT,
                        created_at INTEGER NOT NULL,
                        updated_at INTEGER NOT NULL,
                        confirm_checks INTEGER NOT NULL,
                        idempotency_key TEXT,
                        request_hash TEXT,
                        archived_at INTEGER NOT NULL
                    )
                    """);
            statement.execute(
                    "CREATE UNIQUE INDEX IF NOT EXISTS idx_archive_idempotency ON batches(idempotency_key)");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS transfers (
                        id INTEGER PRIMARY KEY,
                        batch_id TEXT NOT NULL,
                        destination TEXT NOT NULL,
                        amount_nano TEXT NOT NULL,
                        comment TEXT,
                        status TEXT NOT NULL,
                        bounceable INTEGER NOT NULL DEFAULT 0,
                        currency TEXT NOT NULL DEFAULT 'TON',
                        archived_at INTEGER NOT NULL
                    )
                    """);
            statement.execute(
                    "CREATE INDEX IF NOT EXISTS idx_archive_transfers_batch ON transfers(batch_id)");
        }
    }

    private boolean archivedKey(String idempotencyKey) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM archive.batches WHERE idempotency_key = ?")) {
            statement.setString(1, idempotencyKey);
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        }
    }

    private IdempotentHit readIdempotent(Connection reading, String table, String idempotencyKey) throws SQLException {
        try (PreparedStatement statement = reading.prepareStatement(
                "SELECT id, request_hash, status, total, tx_hash, error FROM " + table
                        + " WHERE idempotency_key = ?")) {
            statement.setString(1, idempotencyKey);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    return null;
                }
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("batchId", result.getString(1));
                body.put("status", result.getString(3));
                body.put("count", result.getInt(4));
                body.put("txHash", result.getString(5));
                body.put("error", result.getString(6));
                return new IdempotentHit(body, result.getString(2));
            }
        }
    }

    private Map<String, Object> readBatch(Connection reading, String table, String batchId) throws SQLException {
        try (PreparedStatement statement = reading.prepareStatement(
                "SELECT status, total, tx_hash, error FROM " + table + " WHERE id = ?")) {
            statement.setString(1, batchId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    return null;
                }
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("batchId", batchId);
                body.put("status", result.getString(1));
                body.put("count", result.getInt(2));
                body.put("txHash", result.getString(3));
                body.put("error", result.getString(4));
                return body;
            }
        }
    }

    private List<Map<String, Object>> transferRows(Connection reading, String table, String batchId)
            throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>();
        try (PreparedStatement statement = reading.prepareStatement(
                "SELECT destination, amount_nano, status, currency FROM " + table
                        + " WHERE batch_id = ? ORDER BY id")) {
            statement.setString(1, batchId);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("to", result.getString(1));
                    row.put("amount", AmountText.fromNano(result.getString(2), result.getString(4)));
                    row.put("currency", result.getString(4));
                    row.put("status", result.getString(3));
                    rows.add(row);
                }
            }
        }
        return rows;
    }

    private void addColumn(String name, String definition) throws SQLException {
        addTransferColumn("batches", name, definition);
    }

    private void addTransferColumn(String table, String name, String definition) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE " + table + " ADD COLUMN " + name + " " + definition);
        } catch (SQLException e) {
            String message = e.getMessage() == null ? "" : e.getMessage().toLowerCase();
            if (!message.contains("duplicate column")) {
                throw e;
            }
        }
    }

    public record QueuedTransfer(long id, String batchId, Transfer transfer) {
    }

    public record BatchOutcome(String batchId, String status, int count, String txHash, String error, boolean terminal) {
    }

    public record SentBatch(String batchId, int count, String txHash, int checks, long sentAt, long createdAt) {
    }

    public record StuckSending(String batchId, int count, String txHash, int sending, int sent, long updatedAt) {
    }

    public record WebhookEvent(long id, String batchId, String payload, int attempts) {
    }

    public record IdempotentHit(Map<String, Object> status, String requestHash) {
    }

    public static final class DuplicateIdempotencyKey extends SQLException {
        public DuplicateIdempotencyKey() {
            super("idempotency key already exists");
        }
    }
}
