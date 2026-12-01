package com.marketplace.media;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * Cross-instance serialization for versioned object erasure.
 *
 * <p>Two concurrent account-erasure retries can target the same S3 key.
 * PostgreSQL advisory locks serialize that critical section across every
 * application instance sharing the database; a JVM-local mutex is not enough.
 * The object-store calls deliberately run under a <em>session</em>-level lock,
 * not inside a long database transaction. This method suspends any ambient
 * transaction, holds one JDBC connection for the bounded key group, and
 * explicitly releases every acquired lock before the connection returns to
 * the pool. If acquisition or release becomes uncertain, the connection is
 * aborted so a pooled session cannot leak a lock.</p>
 *
 * <p>All keys are normalized, deduplicated and sorted before acquisition.
 * Callers process bounded groups, keeping both lock count and the period a
 * connection is checked out under control. Hash collisions can only
 * over-serialize unrelated keys; they cannot permit a concurrent critical
 * section to overlap.</p>
 */
@Service
public class MediaObjectPurgeLock implements ObjectPurgeLock {

    private static final String ACQUIRE_SQL =
            "SELECT pg_advisory_lock(hashtextextended(?, 0))";
    private static final String RELEASE_SQL =
            "SELECT pg_advisory_unlock(hashtextextended(?, 0))";
    private static final String LOCK_NAMESPACE = "marketplace-media-object:";

    private final JdbcTemplate jdbcTemplate;

    public MediaObjectPurgeLock(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Runs the action while holding exclusive database-session locks for all
     * object keys. Acquisition is ordered to prevent lock cycles between
     * overlapping groups; release runs in reverse order.
     */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void withLocks(String bucket, Collection<String> objectKeys, Runnable action) {
        Objects.requireNonNull(bucket, "bucket");
        Objects.requireNonNull(objectKeys, "objectKeys");
        Objects.requireNonNull(action, "action");

        List<String> lockIds = objectKeys.stream()
                .filter(Objects::nonNull)
                .filter(key -> !key.isBlank())
                .distinct()
                .sorted()
                .map(key -> LOCK_NAMESPACE + bucket + ":" + key)
                .toList();
        if (lockIds.isEmpty()) {
            action.run();
            return;
        }

        jdbcTemplate.execute((ConnectionCallback<Void>) connection -> {
            List<String> acquired = new ArrayList<>(lockIds.size());
            try {
                for (String lockId : lockIds) {
                    acquire(connection, lockId);
                    acquired.add(lockId);
                }
            } catch (SQLException acquisitionFailure) {
                // The server may have granted the current lock even if its
                // response was lost. Abort the session to release that lock
                // and every previously acquired lock deterministically.
                abort(connection, acquisitionFailure);
                throw acquisitionFailure;
            }

            Throwable actionFailure = null;
            try {
                action.run();
            } catch (RuntimeException | Error failure) {
                actionFailure = failure;
                throw failure;
            } finally {
                SQLException releaseFailure = null;
                for (int index = acquired.size() - 1; index >= 0; index--) {
                    try {
                        release(connection, acquired.get(index));
                    } catch (SQLException failure) {
                        if (releaseFailure == null) {
                            releaseFailure = failure;
                        } else {
                            releaseFailure.addSuppressed(failure);
                        }
                    }
                }
                if (releaseFailure != null) {
                    // A connection with a possibly-held session lock must
                    // never be returned as a healthy pooled connection.
                    abort(connection, releaseFailure);
                    if (actionFailure != null) {
                        actionFailure.addSuppressed(releaseFailure);
                    } else {
                        throw releaseFailure;
                    }
                }
            }
            return null;
        });
    }

    private static void acquire(Connection connection, String lockId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(ACQUIRE_SQL)) {
            statement.setString(1, lockId);
            statement.execute();
        }
    }

    private static void release(Connection connection, String lockId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(RELEASE_SQL)) {
            statement.setString(1, lockId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next() || !result.getBoolean(1)) {
                    throw new SQLException("PostgreSQL advisory lock was not held during release");
                }
            }
        }
    }

    private static void abort(Connection connection, SQLException originalFailure) {
        try {
            connection.abort(Runnable::run);
        } catch (SQLException abortFailure) {
            originalFailure.addSuppressed(abortFailure);
        }
    }
}

/**
 * Narrow injection seam: the storage channel does not know how advisory locks
 * are implemented; production uses PostgreSQL, while isolated S3 tests can
 * execute the action synchronously.
 */
@FunctionalInterface
interface ObjectPurgeLock {
    void withLocks(String bucket, Collection<String> objectKeys, Runnable action);
}
