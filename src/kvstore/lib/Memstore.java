package kvstore.lib;

import static java.lang.foreign.ValueLayout.*;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class Memstore {
  // (8 bytes) = left (28 bits) + right (28 bits) + flags (8 bits)
  // + (4 bytes) hash + (4 bytes) xmin + (4 bytes) xmax
  // + (4 bytes) key length (8 bits) + value length (24 bits)
  // left and right are the treap's child pointers.
  // xmin is the ID of the transaction that created the item.
  // xmax is the ID of the transaction that disposed of the item.
  // Both can be 0 when the change was performed outside of a transaction.
  // We use a very simple single-threaded transaction
  // model where aborted transactions get reversed.
  // MVCC is left as an exercise for the reader.
  private static final long HEADER_SIZE = 24;
  private static final long EXPIRES_SIZE = 4;

  private static final long REL_LINKS_FLAGS = 0;
  private static final long REL_KEY_HASH = 8;
  private static final long REL_XMIN = 12;
  private static final long REL_XMAX = 16;
  private static final long REL_LENS = 20;

  // Flag bits
  // Bits 5-7 are reserved for future use.

  // Bits 0-2 hold the item's type.
  // Only bit 0 is currently used.
  private static final int TYPE_STRING = 0;
  private static final int TYPE_LIST = 1;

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

  // Left and right pointers for a simple treap implementation
  // based on https://nrk.neocities.org/articles/simple-treap
  // except that we retain left and right pointers
  // and we use a hash of the key for priorities
  // rather than a random number generator.
  // The child pointers are 28 bits, (offset / 8) + 1
  // 0 means there is no child at that position.
  private static final long POINTER_MASK = (1L << 28) - 1;
  private static final int LEFT_SHIFT = 36;
  private static final int RIGHT_SHIFT = 8;

  private final MemorySegment mem;

  // The root of the treap.
  private long root = -1;

  // The next offset following all allocated memory.
  private long nextFreeOffset = 0;

  // The active transaction. 0 when no transaction is active.
  private int txn = 0;
  // A counter for the last transaction number.
  private int lastTxn = 0;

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
  // as seen in https://nullprogram.com/blog/2018/07/31/
  // and
  // https://github.com/vigna/fastutil/blob/e70f36a137c349efa50f346818d16917a9f91986/src/it/unimi/dsi/fastutil/HashCommon.java#L34-L49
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

  // Returns the offset of the treap node for k
  // or -1 if k is not in the treap.
  // Returns expired and deleted nodes.
  private long findNode(MemorySegment k) {
    long offset = root;

    while (offset != -1) {
      int c = compareNode(offset, k);
      if (c == 0) return offset;
      // If k < the node's key, look for k on the left.
      offset = c > 0 ? itemLeft(offset) : itemRight(offset);
    }

    return -1;
  }

  // Returns the offset of a valid treap node for k,
  // or -1 if there is no valid node for k.
  private long findItemOffsetExisting(byte[] k) {
    long node = findNode(MemorySegment.ofArray(k));

    if (node == -1) return -1;

    int expires = itemExpires(node);
    if (expires == -1 || expires > nowSeconds()) return node;
    return -1;
  }

  private long findItemOffsetTyped(byte[] k, int type) {
    long offset = findItemOffsetExisting(k);

    if (offset >= 0 && itemType(offset) != type) {
      throw new IllegalArgumentException("Type mismatch");
    }

    return offset;
  }

  // Returns the new subtree root after inserting item into the subtree.
  // The caller must store the new subtree root as their node's child.
  private long insert(long rootOffset, long itemOffset, MemorySegment k) {
    // At an empty slot, so just insert the new item here.
    if (rootOffset == -1) return itemOffset;

    // k < goes on the left
    // k >= goes on the right
    // After inserting, check if the child's priority is greater than ours.
    // If so, rotate it over us to keep the priority order correct.
    if (compareNode(rootOffset, k) > 0) {
      long childOffset = insert(itemLeft(rootOffset), itemOffset, k);
      setItemLeft(rootOffset, childOffset);
      if (itemHash(childOffset) > itemHash(rootOffset)) return rotateRight(rootOffset);
    } else {
      long childOffset = insert(itemRight(rootOffset), itemOffset, k);
      setItemRight(rootOffset, childOffset);
      if (itemHash(childOffset) > itemHash(rootOffset)) return rotateLeft(rootOffset);
    }

    return rootOffset;
  }

  // Returns the new subtree root after replacing item in-place in the subtree.
  // The caller must store the new subtree root as their node's child.
  private long replace(long rootOffset, long oldOffset, long itemOffset, MemorySegment k) {
    if (rootOffset == oldOffset) {
      setItemLeft(itemOffset, itemLeft(oldOffset));
      setItemRight(itemOffset, itemRight(oldOffset));
      return itemOffset;
    }

    if (compareNode(rootOffset, k) > 0) {
      long newChild = replace(itemLeft(rootOffset), oldOffset, itemOffset, k);
      setItemLeft(rootOffset, newChild);
    } else {
      long newChild = replace(itemRight(rootOffset), oldOffset, itemOffset, k);
      setItemRight(rootOffset, newChild);
    }

    return rootOffset;
  }

  private long rotateLeft(long offset) {
    long right = itemRight(offset);
    setItemRight(offset, itemLeft(right));
    setItemLeft(right, offset);
    return right;
  }

  private long rotateRight(long offset) {
    long left = itemLeft(offset);
    setItemLeft(offset, itemRight(left));
    setItemRight(left, offset);
    return left;
  }

  // Short helpers to read metadata.
  // I expect the JVM to inline these.
  private static long decodePointer(long pointer) {
    pointer &= POINTER_MASK;
    if (pointer == 0) return -1;
    return (pointer - 1) * 8;
  }

  private static long encodePointer(long offset) {
    if (offset == -1) return 0;
    return offset / 8 + 1;
  }

  private int itemFlags(long offset) {
    return (int) mem.get(JAVA_LONG, offset + REL_LINKS_FLAGS) & 0xFF;
  }

  private long itemLeft(long offset) {
    return decodePointer(mem.get(JAVA_LONG, offset + REL_LINKS_FLAGS) >>> LEFT_SHIFT);
  }

  private long itemRight(long offset) {
    return decodePointer(mem.get(JAVA_LONG, offset + REL_LINKS_FLAGS) >>> RIGHT_SHIFT);
  }

  private void setItemLeft(long offset, long child) {
    setPointer(offset, LEFT_SHIFT, child);
  }

  private void setItemRight(long offset, long child) {
    setPointer(offset, RIGHT_SHIFT, child);
  }

  private void setPointer(long offset, int shift, long child) {
    long word = mem.get(JAVA_LONG, offset + REL_LINKS_FLAGS);
    word &= ~(POINTER_MASK << shift);
    word |= encodePointer(child) << shift;
    mem.set(JAVA_LONG, offset + REL_LINKS_FLAGS, word);
  }

  private void setItemFlag(long offset, int flag) {
    long links_flags = mem.get(JAVA_LONG, offset + REL_LINKS_FLAGS);
    mem.set(JAVA_LONG, offset + REL_LINKS_FLAGS, links_flags | flag);
  }

  private void clearItemFlag(long offset, int flag) {
    long links_flags = mem.get(JAVA_LONG, offset + REL_LINKS_FLAGS);
    mem.set(JAVA_LONG, offset + REL_LINKS_FLAGS, links_flags & ~flag);
  }

  private void markItemDead(long offset) {
    setItemFlag(offset, FLAG_DEAD);
    mem.set(JAVA_INT, offset + REL_XMAX, txn);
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

  private int itemType(long offset) {
    return itemFlags(offset) & 0b111;
  }

  private int itemValLength(long offset) {
    return mem.get(JAVA_INT, offset + REL_LENS) & MAX_VAL_LEN;
  }

  private byte[] itemValue(long offset) {
    int n = itemValLength(offset);
    byte[] v = new byte[n];
    MemorySegment.copy(mem, JAVA_BYTE, itemKeyOffset(offset) + itemKeyLength(offset), v, 0, n);
    return v;
  }

  private int itemXmax(long offset) {
    return mem.get(JAVA_INT, offset + REL_XMAX);
  }

  private int itemXmin(long offset) {
    return mem.get(JAVA_INT, offset + REL_XMIN);
  }

  public synchronized boolean set(byte[] k, byte[] v) {
    return setRaw(k, v, -1, TYPE_STRING);
  }

  // Sets an item with optional expiration.
  // expires of -1 indicates no expiration.
  private boolean setRaw(byte[] k, byte[] v, int expires, int type) {
    if (k.length == 0) throw new IllegalArgumentException("Key cannot be empty.");
    if (k.length > MAX_KEY_LEN) throw new IllegalArgumentException("Key is too long.");
    if (v.length > MAX_VAL_LEN) throw new IllegalArgumentException("Value is too long.");

    int hash = bytesHash(k);
    MemorySegment key = MemorySegment.ofArray(k);
    long expiresSize = expires == -1 ? 0 : EXPIRES_SIZE;
    long itemSize = align8(HEADER_SIZE + expiresSize + k.length + v.length);
    long old = findNode(key);

    long itemOffset;
    long links;
    // If in a transaction, we don't overwrite so that rollbacks work.
    if (old != -1 && itemSize(old) == itemSize && (txn == 0 || itemXmin(old) == txn)) {
      // New item has same size as the old, so overwrite old.
      itemOffset = old;
      // Keep the links, zero out the flags.
      links = mem.get(JAVA_LONG, old + REL_LINKS_FLAGS) & ~0xFFL;
    } else {
      if (nextFreeOffset + itemSize > mem.byteSize()) return false; // OOM

      // Create a new item in the free space.
      itemOffset = nextFreeOffset;
      nextFreeOffset += itemSize;
      links = 0;
    }

    int flags = type | (expires == -1 ? 0 : FLAG_HAS_EXPIRES);
    mem.set(JAVA_LONG, itemOffset + REL_LINKS_FLAGS, links | flags);
    mem.set(JAVA_INT, itemOffset + REL_KEY_HASH, hash);
    mem.set(JAVA_INT, itemOffset + REL_XMIN, txn);
    mem.set(JAVA_INT, itemOffset + REL_XMAX, 0);
    mem.set(JAVA_INT, itemOffset + REL_LENS, k.length << 24 | v.length);

    long offset = itemOffset + HEADER_SIZE;
    if (expires != -1) {
      mem.set(JAVA_INT, offset, expires);
      offset += EXPIRES_SIZE;
    }

    MemorySegment.copy(k, 0, mem, JAVA_BYTE, offset, k.length);
    offset += k.length;

    MemorySegment.copy(v, 0, mem, JAVA_BYTE, offset, v.length);

    if (itemOffset != old) {
      if (old == -1) {
        root = insert(root, itemOffset, key);
      } else {
        // Don't overwrite the xmax of an existing dead item.
        if ((itemFlags(old) & FLAG_DEAD) == 0) markItemDead(old);
        root = replace(root, old, itemOffset, key);
      }
    }

    return true;
  }

  public synchronized boolean delete(byte[] k) {
    long offset = findItemOffsetExisting(k);
    if (offset < 0) return false;

    markItemDead(offset);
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
    // If in a transaction, we don't overwrite so that rollbacks work.
    if (itemExpires(offset) != -1 && (txn == 0 || itemXmin(offset) == txn)) {
      mem.set(JAVA_INT, offset + HEADER_SIZE, expiration);
      return true;
    }

    // Rewrite the item with an expires field.
    return setRaw(k, itemValue(offset), expiration, itemType(offset));
  }

  public synchronized boolean begin() {
    if (txn != 0) return false;

    txn = ++lastTxn;
    return true;
  }

  // We don't have to do anything special when a transaction
  // is committed, since aborts are responsible for removing stale data.
  public synchronized boolean commit() {
    if (txn == 0) return false;

    txn = 0;
    return true;
  }

  // When a transaction is aborted, we have to roll back all of the
  // items that it created with xmin = txn and all of the items that it
  // removed with xmax = txn.
  public synchronized boolean abort() {
    if (txn == 0) return false;

    // Scan each item in series.
    for (long offset = 0; offset < nextFreeOffset; offset += itemSize(offset)) {
      if (txn == itemXmin(offset)) {
        setItemFlag(offset, FLAG_DEAD);
      } else if (txn == itemXmax(offset)) {
        // Reverse markItemDead
        clearItemFlag(offset, FLAG_DEAD);
        mem.set(JAVA_INT, offset + REL_XMAX, 0);
        MemorySegment k = mem.asSlice(itemKeyOffset(offset), itemKeyLength(offset));
        long node = findNode(k);
        if (node != offset) root = replace(root, node, offset, k);
      }
    }

    txn = 0;
    return true;
  }

  public synchronized void flush() {
    root = -1;
    nextFreeOffset = 0;
    mem.fill((byte) 0);

    // flush wipes out all transaction records
    txn = 0;
    lastTxn = 0;
  }

  public synchronized byte[] get(byte[] k) {
    long offset = findItemOffsetTyped(k, TYPE_STRING);
    if (offset < 0) return null;
    return itemValue(offset);
  }

  // Adds vs to the left or the right of the list at k.
  public synchronized boolean push(byte[] k, boolean left, byte[]... vs) {
    long offset = findItemOffsetTyped(k, TYPE_LIST);
    byte[] list;
    int expires;

    if (offset < 0) {
      list = new byte[0];
      expires = -1;
    } else {
      list = itemValue(offset);
      expires = itemExpires(offset);
    }

    int size = list.length;
    for (byte[] v : vs) size += 4 + v.length;

    ByteBuffer b = ByteBuffer.allocate(size);
    if (!left) b.put(list);
    for (byte[] v : vs) b.putInt(v.length).put(v);
    if (left) b.put(list);

    return setRaw(k, b.array(), expires, TYPE_LIST);
  }

  // Returns the first element of the list at k and removes it
  // from the stored list.
  public synchronized byte[] lpop(byte[] k) {
    long offset = findItemOffsetTyped(k, TYPE_LIST);
    if (offset < 0) return null;

    byte[] list = itemValue(offset);
    int firstEnd = 4 + ByteBuffer.wrap(list).getInt();
    byte[] first = Arrays.copyOfRange(list, 4, firstEnd);
    byte[] rest = Arrays.copyOfRange(list, firstEnd, list.length);

    // Empty lists are just deleted.
    if (rest.length == 0) {
      markItemDead(offset);
    } else if (!setRaw(k, rest, itemExpires(offset), TYPE_LIST)) {
      throw new RuntimeException("Out of memory.");
    }
    return first;
  }

  // Returns the list elements from start to stop, inclusive.
  public synchronized List<byte[]> lrange(byte[] k, int start, int stop) {
    long offset = findItemOffsetTyped(k, TYPE_LIST);
    if (offset < 0) return List.of();

    List<byte[]> elements = listElements(itemValue(offset));
    int n = elements.size();
    if (start < 0) start = Math.max(0, start + n);
    if (stop < 0) stop += n;
    stop = Math.min(stop, n - 1);
    if (start > stop) return List.of();
    return elements.subList(start, stop + 1);
  }

  // Hashes are implemented as lists with alternating field
  // and value elements. HSET just appends to the list,
  // so we have to find the last matching field in the list.
  public synchronized byte[] hget(byte[] k, byte[] field) {
    long offset = findItemOffsetTyped(k, TYPE_LIST);
    if (offset < 0) return null;

    List<byte[]> elements = listElements(itemValue(offset));
    byte[] v = null;
    for (int i = 0; i + 1 < elements.size(); i += 2) {
      if (Arrays.equals(elements.get(i), field)) v = elements.get(i + 1);
    }
    return v;
  }

  private static List<byte[]> listElements(byte[] list) {
    List<byte[]> elements = new ArrayList<>();
    ByteBuffer b = ByteBuffer.wrap(list);
    while (b.hasRemaining()) {
      byte[] e = new byte[b.getInt()];
      b.get(e);
      elements.add(e);
    }
    return elements;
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

  // Returns the comparison of the offset's key to k.
  private int compareNode(long offset, MemorySegment k) {
    return compareKey(itemKeyOffset(offset), itemKeyLength(offset), k);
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
