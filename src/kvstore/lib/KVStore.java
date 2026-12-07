package kvstore.lib;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.List;

public class KVStore {
  // 10 MiB
  private static final long DEFAULT_MEMSTORE_SIZE_BYTES = 10 * 1024 * 1024;

  private final Memstore memstore = new Memstore(DEFAULT_MEMSTORE_SIZE_BYTES);
  // Commands are not recorded until a db is set.
  private OutputStream db;

  public void setDb(OutputStream db) {
    this.db = db;
  }

  private void record(String cmd, byte[]... args) {
    if (db == null) return;
    try {
      db.write(new Long(Memstore.nowSeconds()).toString().getBytes());
      db.write(' ');
      db.write(cmd.getBytes());
      for (byte[] arg : args) {
        db.write(' ');
        db.write(arg);
      }
      db.write('\n');
      db.flush();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  public boolean abort() {
    if (!memstore.abort()) return false;

    record("ABORT");
    return true;
  }

  public boolean begin() {
    if (!memstore.begin()) return false;

    record("BEGIN");
    return true;
  }

  public boolean commit() {
    if (!memstore.commit()) return false;

    record("COMMIT");
    return true;
  }

  public boolean delete(byte[] k) {
    record("DEL", k);
    return memstore.delete(k);
  }

  public boolean exists(byte[] k) {
    return memstore.exists(k);
  }

  public boolean expire(byte[] k, long ttlSeconds) {
    record("EXPIRE", k, new Long(ttlSeconds).toString().getBytes());
    return memstore.expire(k, ttlSeconds);
  }

  public void flush() {
    record("FLUSHDB");
    memstore.flush();
  }

  public byte[] get(byte[] k) {
    return memstore.get(k);
  }

  public synchronized Long incr(byte[] k, long n) {
    Long v = memstore.incr(k, n);
    if (v != null) record("SET", k, v.toString().getBytes());
    return v;
  }

  public byte[] lpop(byte[] k) {
    record("LPOP", k);
    return memstore.lpop(k);
  }

  public byte[] hget(byte[] k, byte[] field) {
    return memstore.hget(k, field);
  }

  public List<byte[]> hgetall(byte[] k) {
    return memstore.lrange(k, 0, -1);
  }

  public boolean hset(byte[] k, byte[] field, byte[] v) {
    record("HSET", k, field, v);
    return memstore.push(k, false, field, v);
  }

  public boolean lpush(byte[] k, byte[] v) {
    record("LPUSH", k, v);
    return memstore.push(k, true, v);
  }

  public List<byte[]> lrange(byte[] k, int start, int stop) {
    return memstore.lrange(k, start, stop);
  }

  public List<byte[]> range(byte[] start, byte[] end) {
    return memstore.range(start, end);
  }

  public boolean rpush(byte[] k, byte[] v) {
    record("RPUSH", k, v);
    return memstore.push(k, false, v);
  }

  public boolean set(byte[] k, byte[] v) {
    record("SET", k, v);
    return memstore.set(k, v);
  }

  public long ttl(byte[] k) {
    return memstore.ttl(k);
  }
}
