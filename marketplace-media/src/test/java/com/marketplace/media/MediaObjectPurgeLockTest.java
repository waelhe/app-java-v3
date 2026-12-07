package com.marketplace.media;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Pins the cross-instance purge lock's ordering and release contract at the
 * JDBC boundary without requiring an external PostgreSQL instance.
 */
class MediaObjectPurgeLockTest {

    @Test
    void acquiresSortedSessionLocksRunsActionAndReleasesInReverseOrder() throws Exception {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        Connection connection = mock(Connection.class);
        List<String> events = new ArrayList<>();
        when(jdbcTemplate.execute(any(ConnectionCallback.class))).thenAnswer(invocation -> {
            ConnectionCallback<?> callback = invocation.getArgument(0);
            return callback.doInConnection(connection);
        });
        when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            PreparedStatement statement = mock(PreparedStatement.class);
            AtomicReference<String> lockId = new AtomicReference<>();
            doAnswer(set -> {
                lockId.set(set.getArgument(1));
                return null;
            }).when(statement).setString(eq(1), anyString());

            if (sql.contains("pg_advisory_lock(")) {
                when(statement.execute()).thenAnswer(execute -> {
                    events.add("acquire:" + lockId.get());
                    return true;
                });
            } else {
                when(statement.executeQuery()).thenAnswer(execute -> {
                    events.add("release:" + lockId.get());
                    ResultSet result = mock(ResultSet.class);
                    when(result.next()).thenReturn(true);
                    when(result.getBoolean(1)).thenReturn(true);
                    return result;
                });
            }
            return statement;
        });

        new MediaObjectPurgeLock(jdbcTemplate).withLocks(
                "media-bucket",
                List.of("listings/2/z.jpg", "listings/1/a.jpg", "listings/2/z.jpg"),
                () -> events.add("action"));

        assertThat(events).containsExactly(
                "acquire:marketplace-media-object:media-bucket:listings/1/a.jpg",
                "acquire:marketplace-media-object:media-bucket:listings/2/z.jpg",
                "action",
                "release:marketplace-media-object:media-bucket:listings/2/z.jpg",
                "release:marketplace-media-object:media-bucket:listings/1/a.jpg");
    }

    @Test
    void releasesEveryAcquiredLockWhenTheStorageActionFails() throws Exception {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        Connection connection = mock(Connection.class);
        List<String> events = new ArrayList<>();
        when(jdbcTemplate.execute(any(ConnectionCallback.class))).thenAnswer(invocation -> {
            ConnectionCallback<?> callback = invocation.getArgument(0);
            return callback.doInConnection(connection);
        });
        when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            PreparedStatement statement = mock(PreparedStatement.class);
            AtomicReference<String> lockId = new AtomicReference<>();
            doAnswer(set -> {
                lockId.set(set.getArgument(1));
                return null;
            }).when(statement).setString(eq(1), anyString());
            if (sql.contains("pg_advisory_lock(")) {
                when(statement.execute()).thenAnswer(execute -> {
                    events.add("acquire:" + lockId.get());
                    return true;
                });
            } else {
                when(statement.executeQuery()).thenAnswer(execute -> {
                    events.add("release:" + lockId.get());
                    ResultSet result = mock(ResultSet.class);
                    when(result.next()).thenReturn(true);
                    when(result.getBoolean(1)).thenReturn(true);
                    return result;
                });
            }
            return statement;
        });
        IllegalStateException storageFailure = new IllegalStateException("S3 unavailable");

        assertThatThrownBy(() -> new MediaObjectPurgeLock(jdbcTemplate).withLocks(
                "media-bucket", List.of("key-b", "key-a"), () -> {
                    events.add("action");
                    throw storageFailure;
                })).isSameAs(storageFailure);

        assertThat(events).containsExactly(
                "acquire:marketplace-media-object:media-bucket:key-a",
                "acquire:marketplace-media-object:media-bucket:key-b",
                "action",
                "release:marketplace-media-object:media-bucket:key-b",
                "release:marketplace-media-object:media-bucket:key-a");
    }
}
