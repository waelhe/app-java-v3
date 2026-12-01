package com.marketplace.media;

import java.util.Collection;

/**
 * Coordinates versioned object erasure across application instances.
 */
@FunctionalInterface
public interface ObjectPurgeLock {
    void withLocks(String bucket, Collection<String> objectKeys, Runnable action);
}
