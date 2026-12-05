package kvstore.lib;

import static java.lang.foreign.ValueLayout.*;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class Memstore {
  // (4) hash + (4) expires + (4) key size + (4) value size
  private static final long HEADER_SIZE = 16;

  private static final long REL_KEY_HASH = 0;
  private static final long REL_EXPIRES = 4;
  private static final long REL_KEY_LEN = 8;
  private static final long REL_VAL_LEN = 12;

  private final MemorySegment mem;

  public Memstore(long sizeBytes) {
    mem = Arena.global().allocate(sizeBytes, 8);
  }

  static long align8(long n) {
    return (n + 7) & ~7L;
  }

  static int bytesHash(byte[] bs) {
    return Arrays.hashCode(bs);
  }

  static long nowSeconds() {
    return System.currentTimeMillis() / 1000;
  }

  private long findItemOffset(byte[] k, int khash, long offset, boolean includeFree) {
    MemorySegment findKey = MemorySegment.ofArray(k);

    while (true) {
      if (offset + HEADER_SIZE > mem.byteSize()) {
        // The MemorySegment is full.
        return -1;
      }

      int hash = itemHash(offset);
      int expires = itemExpires(offset);
      int keyLen = itemKeyLength(offset);

      if (keyLen == 0) {
        if (includeFree) {
          return offset;
        } else {
          return -1;
        }
      }

      if (hash == khash
          && k.length == keyLen
          && (expires == -1 || expires > nowSeconds())
          && MemorySegment.mismatch(
                  mem, offset + HEADER_SIZE, offset + HEADER_SIZE + keyLen, findKey, 0, keyLen)
              == -1) {
        return offset;
      }
      int valLen = itemValLength(offset);
      offset += align8(HEADER_SIZE + keyLen + valLen);
    }
  }

  private long findItemOffsetExisting(byte[] k) {
    return findItemOffset(k, bytesHash(k), 0, false);
  }

  // Short helpers to read metadata.
  // I expect the JVM to inline these.
  private int itemExpires(long offset) {
    return mem.get(JAVA_INT, offset + REL_EXPIRES);
  }

  private int itemKeyLength(long offset) {
    return mem.get(JAVA_INT, offset + REL_KEY_LEN);
  }

  private int itemHash(long offset) {
    return mem.get(JAVA_INT, offset + REL_KEY_HASH);
  }

  private int itemValLength(long offset) {
    return mem.get(JAVA_INT, offset + REL_VAL_LEN);
  }

  public synchronized boolean set(byte[] k, byte[] v) {
    if (k.length == 0) throw new IllegalArgumentException("Key cannot be empty.");

    int hash = bytesHash(k);
    long itemOffset = findItemOffset(k, hash, 0, true);
    long itemSize = align8(HEADER_SIZE + k.length + v.length);

    // We didn't find a slot at all, OOM
    if (itemOffset < 0) return false;

    // We found a free slot at the end or we happened to find a used slot
    // near the end
    // AND there is not enough space, OOM
    if (itemOffset + itemSize > mem.byteSize()) return false;

    int kLen = itemKeyLength(itemOffset);
    int vLen = itemValLength(itemOffset);
    long oldSize = align8(HEADER_SIZE + kLen + vLen);

    // We found a used slot and aligned size differs
    if (kLen > 0 && itemSize != oldSize) {
      long oldOffset = itemOffset;

      // Find a new slot
      itemOffset = findItemOffset(k, hash, oldOffset + oldSize, true);
      if (itemOffset < 0 || itemOffset + itemSize > mem.byteSize()) return false; // OOM

      // Mark the old item as deleted
      mem.set(JAVA_INT, oldOffset + REL_EXPIRES, 0);
    }

    // We found a free slot at the end and there is enough space
    // OR we found a used slot and aligned size is the same

    long offset = itemOffset + REL_KEY_HASH;
    mem.set(JAVA_INT, offset, hash);

    offset = itemOffset + REL_EXPIRES;
    mem.set(JAVA_INT, offset, -1);

    offset = itemOffset + REL_KEY_LEN;
    mem.set(JAVA_INT, offset, k.length);

    offset = itemOffset + REL_VAL_LEN;
    mem.set(JAVA_INT, offset, v.length);

    offset = itemOffset + HEADER_SIZE;
    MemorySegment.copy(k, 0, mem, JAVA_BYTE, offset, k.length);
    offset += k.length;

    MemorySegment.copy(v, 0, mem, JAVA_BYTE, offset, v.length);

    return true;
  }

  public synchronized boolean delete(byte[] k) {
    long offset = findItemOffsetExisting(k);
    if (offset < 0) return false;

    mem.set(JAVA_INT, offset + REL_EXPIRES, 0);
    return true;
  }

  public synchronized boolean exists(byte[] k) {
    return 0 <= findItemOffsetExisting(k);
  }

  public synchronized boolean expire(byte[] k, long ttlSeconds) {
    if (ttlSeconds < 1) throw new IllegalArgumentException("TTL must be >= 1");

    long offset = findItemOffsetExisting(k);
    if (offset < 0) return false;

    int expiration = (int) (nowSeconds() + ttlSeconds);
    mem.set(JAVA_INT, offset + REL_EXPIRES, expiration);
    return true;
  }

  public synchronized void flush() {
    mem.fill((byte) 0);
  }

  public synchronized byte[] get(byte[] k) {
    long offset = findItemOffsetExisting(k);
    if (offset < 0) return null;

    int kLen = itemKeyLength(offset);
    int vLen = itemValLength(offset);

    long vOffset = offset + HEADER_SIZE + kLen;
    byte[] v = new byte[vLen];
    MemorySegment.copy(mem, JAVA_BYTE, vOffset, v, 0, vLen);
    return v;
  }

  public synchronized Long incr(byte[] k, long n) {
    byte[] v = get(k);
    long x = 0;
    if (v != null) {
      try {
        x = Long.parseLong(new String(v));
      } catch (NumberFormatException e) {
        return null;
      }
    }
    x += n;
    return set(k, Long.toString(x).getBytes()) ? x : null;
  }

  private int compareKey(long offset, int keyLen, MemorySegment k) {
    long i = MemorySegment.mismatch(mem, offset, offset + keyLen, k, 0, k.byteSize());

    // The keys are equal.
    if (i == -1) return 0;

    // When one key is a prefix of the other, the prefix comes first.
    if (i == keyLen) return -1;
    if (i == k.byteSize()) return 1;

    return Byte.compareUnsigned(mem.get(JAVA_BYTE, offset + i), k.get(JAVA_BYTE, i));
  }

  public synchronized List<byte[]> range(byte[] start, byte[] end) {
    List<byte[]> keys = new ArrayList<>();
    MemorySegment startSeg = MemorySegment.ofArray(start);
    MemorySegment endSeg = MemorySegment.ofArray(end);
    long now = nowSeconds();
    long offset = 0;

    while (offset + HEADER_SIZE <= mem.byteSize()) {
      int expires = itemExpires(offset);
      int keyLen = itemKeyLength(offset);
      if (keyLen == 0) break;

      long keyOffset = offset + HEADER_SIZE;
      if ((expires == -1 || expires > now)
          && compareKey(keyOffset, keyLen, startSeg) >= 0
          && (end.length == 0 || compareKey(keyOffset, keyLen, endSeg) <= 0)) {
        byte[] k = new byte[keyLen];
        MemorySegment.copy(mem, JAVA_BYTE, keyOffset, k, 0, keyLen);
        keys.add(k);
      }
      offset += align8(HEADER_SIZE + keyLen + itemValLength(offset));
    }

    keys.sort(Arrays::compareUnsigned);
    return keys;
  }

  public synchronized long ttl(byte[] k) {
    long offset = findItemOffsetExisting(k);
    if (offset < 0) return -2;
    int expires = itemExpires(offset);
    if (expires == -1) return -1;
    return expires - nowSeconds();
  }
}
