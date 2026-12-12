type Bucket = { count: number; resetAt: number };

const buckets = new Map<string, Bucket>();
const MAX_KEYS = 10_000;

/**
 * Best-effort in-memory fixed-window limiter with bounded oldest-entry eviction.
 * Evicts expired entries first, then evicts only the oldest entries when full so
 * active rate-limit buckets cannot be mass-reset by a flood of unique keys.
 */
export function rateLimit(key: string, limit: number, windowMs: number, now = Date.now()): boolean {
  const existing = buckets.get(key);
  if (existing && existing.resetAt > now) {
    existing.count += 1;
    // Refresh recency for LRU ordering
    buckets.delete(key);
    buckets.set(key, existing);
    return existing.count <= limit;
  }

  if (existing) {
    buckets.delete(key);
  }

  if (buckets.size >= MAX_KEYS) {
    for (const [k, b] of buckets) {
      if (b.resetAt <= now) buckets.delete(k);
    }
    while (buckets.size >= MAX_KEYS) {
      const oldestKey = buckets.keys().next().value;
      if (oldestKey === undefined) break;
      buckets.delete(oldestKey);
    }
  }

  buckets.set(key, { count: 1, resetAt: now + windowMs });
  return true;
}

export function clientIp(request: Request): string {
  const fwd = request.headers.get("x-forwarded-for");
  return fwd?.split(",")[0]?.trim() || request.headers.get("x-real-ip") || "unknown";
}

export function resetRateLimits() {
  buckets.clear();
}
