package com.validexia.platform.security;

import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;

/**
 * M3.50 (finding F-02): in-process token-bucket rate limiter, zero dependencies.
 *
 * <p>Each key owns a bucket whose capacity is the configured per-minute limit; tokens refill
 * continuously at that many per minute, so the limit is both the burst allowance and the sustained
 * rate. The clock is injected so refill behaviour is testable without sleeping.
 *
 * <p>Memory is bounded by {@code maxBuckets}: when a new key arrives at capacity, idle full buckets
 * are evicted first and then the least-recently-used bucket. An attacker rotating keys therefore
 * evicts buckets (including, eventually, their own) instead of growing the map without bound; the
 * worst case is a legitimately idle bucket being forgotten, which only resets that caller to a full
 * bucket.
 *
 * <p><b>Single-instance limitation:</b> buckets live in this JVM. With N replicas the effective
 * limit is N times the configured value, and a restart resets every bucket. That is acceptable for
 * the single-instance staging shape and still bounds abuse per instance; a shared store (platform
 * limits or Redis) is the documented follow-up before multi-instance production. See {@code
 * docs/security/M3.50-rate-limiting.md}.
 */
public class TokenBucketRateLimiter {

  /** Outcome of one acquisition attempt. */
  public record Decision(
      boolean allowed, int limit, int remaining, long retryAfterSeconds, long resetEpochSeconds) {}

  private static final class Bucket {
    private double tokens;
    private long lastRefillMillis;
    private volatile long lastAccessMillis;

    Bucket(double tokens, long nowMillis) {
      this.tokens = tokens;
      this.lastRefillMillis = nowMillis;
      this.lastAccessMillis = nowMillis;
    }
  }

  private final Clock clock;
  private final int maxBuckets;
  private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();

  public TokenBucketRateLimiter(Clock clock, int maxBuckets) {
    this.clock = clock;
    this.maxBuckets = maxBuckets;
  }

  /**
   * Tries to take one token from {@code key}'s bucket, creating it full on first sight. {@code
   * perMinute} is both capacity and refill rate; callers must pass a stable value per key prefix.
   */
  public Decision tryAcquire(String key, int perMinute) {
    long now = clock.millis();
    Bucket bucket = buckets.computeIfAbsent(key, k -> new Bucket(perMinute, now));
    if (buckets.size() > maxBuckets) {
      evict(now, key);
    }
    synchronized (bucket) {
      double refill = (now - bucket.lastRefillMillis) * (perMinute / 60_000.0);
      if (refill > 0) {
        bucket.tokens = Math.min(perMinute, bucket.tokens + refill);
        bucket.lastRefillMillis = now;
      }
      bucket.lastAccessMillis = now;
      if (bucket.tokens >= 1.0) {
        bucket.tokens -= 1.0;
        return new Decision(
            true,
            perMinute,
            (int) Math.floor(bucket.tokens),
            0,
            resetEpochSeconds(bucket, perMinute, now));
      }
      double deficit = 1.0 - bucket.tokens;
      long retryAfter = Math.max(1L, (long) Math.ceil(deficit * 60.0 / perMinute));
      return new Decision(
          false, perMinute, 0, retryAfter, resetEpochSeconds(bucket, perMinute, now));
    }
  }

  /** Epoch second at which the bucket will be full again at the current refill rate. */
  private static long resetEpochSeconds(Bucket bucket, int perMinute, long nowMillis) {
    double missing = perMinute - bucket.tokens;
    long millisToFull = (long) Math.ceil(missing * 60_000.0 / perMinute);
    return (nowMillis + millisToFull) / 1000L;
  }

  private void evict(long nowMillis, String protectedKey) {
    // First pass: buckets idle for over a minute have refilled to full anyway, so forgetting
    // them changes nothing for their owners.
    buckets.forEach(
        (key, bucket) -> {
          if (!key.equals(protectedKey) && nowMillis - bucket.lastAccessMillis > 60_000L) {
            buckets.remove(key, bucket);
          }
        });
    // Second pass: still over capacity — drop least-recently-used until within bound.
    while (buckets.size() > maxBuckets) {
      String eldestKey = null;
      long eldestAccess = Long.MAX_VALUE;
      for (var entry : buckets.entrySet()) {
        if (!entry.getKey().equals(protectedKey)
            && entry.getValue().lastAccessMillis < eldestAccess) {
          eldestAccess = entry.getValue().lastAccessMillis;
          eldestKey = entry.getKey();
        }
      }
      if (eldestKey == null || buckets.remove(eldestKey) == null) {
        return;
      }
    }
  }

  /** Visible for tests: current number of tracked buckets. */
  int bucketCount() {
    return buckets.size();
  }
}
