package kvstore.lib;

import static java.lang.foreign.ValueLayout.*;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class Memstore {
  // (8 bytes) = left (28 bits) + right (28 bits) + flags (8 bits)
  // + (4 bytes) hash + (4 bytes) xmin + (4 bytes) xmax
  // + (4 bytes) key length (8 bits) + value length (24 bits)
  // left and right are reserved for future pointers.
  // xmin and xmax are reserved for future MVCC.
  private static final long HEADER_SIZE = 24;
  private static final long EXPIRES_SIZE = 4;

  private static final long REL_LINKS_FLAGS = 0;
  private static final long REL_KEY_HASH = 8;
  private static final long REL_XMIN = 12;
  private static final long REL_XMAX = 16;
  private static final long REL_LENS = 20;

  // Flag bits
  // Bits 0-2 and 5-8 are reserved for future use.

  // Indicates that the item has a 4-byte expires time
  // right after the header, before the key.
  private static final int FLAG_HAS_EXPIRES = 1 << 3;

  // The item is not visible to any active transactions due to
  // deletion, expiration, having an updated value for the key
  // written elsewhere, or having been created by an
  // aborted transaction.
  private static final int FLAG_DEAD = 1 << 4;

  private static final int MAX_KEY_LEN = 0xFF;
  private static final int MAX_VAL_LEN = 0xFFFFFF;

  private final MemorySegment mem;

  public Memstore(long sizeBytes) {
    mem = Arena.global().allocate(sizeBytes, 8);
  }

  static long align8(long n) {
    return (n + 7) & ~7L;
  }

  // Returns a hash of the bytes.
  // We start with the normal Java hash, but this is not suitable for
  // purposes that need randomly-distributed inputs because similar bytes
  // produce similar hashes.
  // We a technique called avalanching to make small input changes cause
  // large changes in the output.
  // See http://zimbry.blogspot.com/2011/09/better-bit-mixing-improving-on.html
  // Since we have 32-bit hashes, we use the 32-bit finalizer from Murmur3
  // as seen in https://github.com/vigna/fastutil/blob/e70f36a137c349efa50f346818d16917a9f91986/src/it/unimi/dsi/fastutil/HashCommon.java#L34-L49
  static int bytesHash(byte[] bs) {
    int h = Arrays.hashCode(bs);
    h ^= h >>> 16;
    h *= 0x85ebca6b;
    h ^= h >>> 13;
    h *= 0xc2b2ae35;
    h ^= h >>> 16;
    return h;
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
                  mem, itemKeyOffset(offset), itemKeyOffset(offset) + keyLen, findKey, 0, keyLen)
              == -1) {
        return offset;
      }
      offset += itemSize(offset);
    }
  }

  private long findItemOffsetExisting(byte[] k) {
    return findItemOffset(k, bytesHash(k), 0, false);
  }

  // Short helpers to read metadata.
  // I expect the JVM to inline these.
  private int itemFlags(long offset) {
    return (int) mem.get(JAVA_LONG, offset + REL_LINKS_FLAGS) & 0xFF;
  }

  private void setItemFlag(long offset, int flag) {
    long links_flags = mem.get(JAVA_LONG, offset + REL_LINKS_FLAGS);
    mem.set(JAVA_LONG, offset + REL_LINKS_FLAGS, links_flags | flag);
  }

  // Returns the item expiration in seconds after the epoch,
  // 0 if it is dead,
  // and -1 if it doesn't expire.
  private int itemExpires(long offset) {
    int flags = itemFlags(offset);
    if ((flags & FLAG_DEAD) != 0) return 0;
    if ((flags & FLAG_HAS_EXPIRES) == 0) return -1;
    return mem.get(JAVA_INT, offset + HEADER_SIZE);
  }

  private long itemKeyOffset(long offset) {
    boolean hasExpires = (itemFlags(offset) & FLAG_HAS_EXPIRES) != 0;
    return offset + HEADER_SIZE + (hasExpires ? EXPIRES_SIZE : 0);
  }

  private long itemSize(long offset) {
    return align8(itemKeyOffset(offset) - offset + itemKeyLength(offset) + itemValLength(offset));
  }

  private int itemKeyLength(long offset) {
    return mem.get(JAVA_INT, offset + REL_LENS) >>> 24;
  }

  private int itemHash(long offset) {
    return mem.get(JAVA_INT, offset + REL_KEY_HASH);
  }

  private int itemValLength(long offset) {
    return mem.get(JAVA_INT, offset + REL_LENS) & MAX_VAL_LEN;
  }

  public synchronized boolean set(byte[] k, byte[] v) {
    return setRaw(k, v, -1);
  }

  // Sets an item with optional expiration.
  // expires of -1 indicates no expiration.
  private boolean setRaw(byte[] k, byte[] v, int expires) {
    if (k.length == 0) throw new IllegalArgumentException("Key cannot be empty.");
    if (k.length > MAX_KEY_LEN) throw new IllegalArgumentException("Key is too long.");
    if (v.length > MAX_VAL_LEN) throw new IllegalArgumentException("Value is too long.");

    int hash = bytesHash(k);
    long itemOffset = findItemOffset(k, hash, 0, true);
    long expiresSize = expires == -1 ? 0 : EXPIRES_SIZE;
    long itemSize = align8(HEADER_SIZE + expiresSize + k.length + v.length);

    // We didn't find a slot at all, OOM
    if (itemOffset < 0) return false;

    // We found a free slot at the end or we happened to find a used slot
    // near the end
    // AND there is not enough space, OOM
    if (itemOffset + itemSize > mem.byteSize()) return false;

    int kLen = itemKeyLength(itemOffset);
    long oldSize = itemSize(itemOffset);

    // We found a used slot and aligned size differs
    if (kLen > 0 && itemSize != oldSize) {
      long oldOffset = itemOffset;

      // Find a new slot
      itemOffset = findItemOffset(k, hash, oldOffset + oldSize, true);
      if (itemOffset < 0 || itemOffset + itemSize > mem.byteSize()) return false; // OOM

      // Mark the old item as deleted
      setItemFlag(oldOffset, FLAG_DEAD);
    }

    // We found a free slot at the end and there is enough space
    // OR we found a used slot and aligned size is the same

    mem.set(JAVA_LONG, itemOffset + REL_LINKS_FLAGS, expires == -1 ? 0 : FLAG_HAS_EXPIRES);
    mem.set(JAVA_INT, itemOffset + REL_KEY_HASH, hash);
    mem.set(JAVA_INT, itemOffset + REL_LENS, k.length << 24 | v.length);

    long offset = itemOffset + HEADER_SIZE;
    if (expires != -1) {
      mem.set(JAVA_INT, offset, expires);
      offset += EXPIRES_SIZE;
    }

    MemorySegment.copy(k, 0, mem, JAVA_BYTE, offset, k.length);
    offset += k.length;

    MemorySegment.copy(v, 0, mem, JAVA_BYTE, offset, v.length);

    return true;
  }

  public synchronized boolean delete(byte[] k) {
    long offset = findItemOffsetExisting(k);
    if (offset < 0) return false;

    setItemFlag(offset, FLAG_DEAD);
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
    if (itemExpires(offset) != -1) {
      mem.set(JAVA_INT, offset + HEADER_SIZE, expiration);
      return true;
    }

    // Rewrite the item with an expires field.
    return setRaw(k, get(k), expiration);
  }

  public synchronized void flush() {
    mem.fill((byte) 0);
  }

  public synchronized byte[] get(byte[] k) {
    long offset = findItemOffsetExisting(k);
    if (offset < 0) return null;

    int kLen = itemKeyLength(offset);
    int vLen = itemValLength(offset);

    long vOffset = itemKeyOffset(offset) + kLen;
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

      long keyOffset = itemKeyOffset(offset);
      if ((expires == -1 || expires > now)
          && compareKey(keyOffset, keyLen, startSeg) >= 0
          && (end.length == 0 || compareKey(keyOffset, keyLen, endSeg) <= 0)) {
        byte[] k = new byte[keyLen];
        MemorySegment.copy(mem, JAVA_BYTE, keyOffset, k, 0, keyLen);
        keys.add(k);
      }
      offset += itemSize(offset);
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
