package kvstore.lib;

import static java.nio.file.StandardOpenOption.APPEND;
import static java.nio.file.StandardOpenOption.CREATE;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

public class KVStore {
  // 10 MiB
  private static final long DEFAULT_MEMSTORE_SIZE_BYTES = 10 * 1024 * 1024;

  private final Memstore memstore = new Memstore(DEFAULT_MEMSTORE_SIZE_BYTES);
  private final OutputStream db;

  public KVStore() throws IOException {
    db = new BufferedOutputStream(Files.newOutputStream(Path.of("data.db"), CREATE, APPEND));
  }

  private void record(String cmd, byte[]... args) {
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

  public boolean set(byte[] k, byte[] v) {
    record("SET", k, v);
    return memstore.set(k, v);
  }

  public long ttl(byte[] k) {
    return memstore.ttl(k);
  }
}
