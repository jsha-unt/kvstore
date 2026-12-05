package kvstore.lib;

public class KVStore {
  // 10 MiB
  private static final long DEFAULT_MEMSTORE_SIZE_BYTES = 10 * 1024 * 1024;

  private final Memstore memstore = new Memstore(DEFAULT_MEMSTORE_SIZE_BYTES);

  public boolean delete(byte[] k) {
    return memstore.delete(k);
  }

  public boolean exists(byte[] k) {
    return memstore.exists(k);
  }

  public boolean expire(byte[] k, long ttlSeconds) {
    return memstore.expire(k, ttlSeconds);
  }

  public void flush() {
    memstore.flush();
  }

  public byte[] get(byte[] k) {
    return memstore.get(k);
  }

  public synchronized Long incr(byte[] k, long n) {
    return memstore.incr(k, n);
  }

  public boolean set(byte[] k, byte[] v) {
    return memstore.set(k, v);
  }

  public long ttl(byte[] k) {
    return memstore.ttl(k);
  }
}
