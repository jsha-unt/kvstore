package kvstore.cli;

import static java.nio.file.StandardOpenOption.APPEND;
import static java.nio.file.StandardOpenOption.CREATE;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import kvstore.lib.KVStore;

public final class Main {
  public static void main(String[] args) throws Exception {
    KVStore kvstore = new KVStore();
    Path db = Path.of("data.db");
    replay(kvstore, db);
    kvstore.setDb(new BufferedOutputStream(Files.newOutputStream(db, CREATE, APPEND)));
    // If a transaction was still active after reading the entire db log,
    // then we don't have the full transaction, and it must be rolled back.
    // This will also write ABORT to the log so future restores will know that
    // the transaction stopped here.
    // If there was no transaction active, then this has no effect.
    kvstore.abort();

    if (args.length > 0) {
      if (!run(kvstore, args)) {
        System.exit(1);
      }
      return;
    }

    // When run with no arguments, commands are read from stdin.
    BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
    String line;
    while ((line = in.readLine()) != null) {
      if (!line.isBlank()) {
        run(kvstore, line.trim().split("\\s+"));
      }
    }
  }

  private static void replay(KVStore kvstore, Path db) throws Exception {
    if (!Files.exists(db)) return;
    PrintStream out = System.out;
    PrintStream err = System.err;
    System.setOut(new PrintStream(OutputStream.nullOutputStream()));
    System.setErr(new PrintStream(OutputStream.nullOutputStream()));
    try {
      for (String line : Files.readAllLines(db)) {
        run(kvstore, line.split(" ", 2)[1].split(" "));
      }
    } finally {
      System.setOut(out);
      System.setErr(err);
    }
  }

  private static boolean run(KVStore kvstore, String[] words) {
    Command command;
    try {
      command = Command.parse(words);
    } catch (Exception e) {
      System.err.println(e.getMessage());
      return false;
    }

    try {
      return execute(kvstore, command);
    } catch (RuntimeException e) {
      System.err.println(e.getMessage());
      return false;
    }
  }

  private static boolean execute(KVStore kvstore, Command command) {
    String[] a = command.args();
    switch (command.name()) {
      case ABORT -> {
        return maybe(kvstore.abort(), "There is no active transaction");
      }
      case BEGIN -> {
        return maybe(kvstore.begin(), "There is already an active transaction");
      }
      case COMMIT -> {
        return maybe(kvstore.commit(), "There is no active transaction");
      }
      case DECR -> {
        return incr(kvstore, a[0].getBytes(), -1);
      }
      case DEL -> {
        if (!kvstore.delete(a[0].getBytes())) {
          System.err.println("Delete failed.");
          return false;
        }
        System.out.println("1");
      }
      case EXISTS -> {
        System.out.println(kvstore.exists(a[0].getBytes()) ? "1" : "0");
      }
      case EXPIRE -> {
        byte[] k = a[0].getBytes();
        long secs = Long.parseLong(a[1]);
        System.out.println(kvstore.expire(k, secs) ? "1" : "0");
      }
      case FLUSHDB -> {
        kvstore.flush();
        System.out.println("OK");
      }
      case GET -> {
        byte[] v = kvstore.get(a[0].getBytes());
        System.out.println(v == null ? "" : new String(v));
      }
      case HGET -> {
        byte[] v = kvstore.hget(a[0].getBytes(), a[1].getBytes());
        System.out.println(v == null ? "" : new String(v));
      }
      case HGETALL -> {
        for (byte[] v : kvstore.hgetall(a[0].getBytes())) {
          System.out.println(new String(v));
        }
      }
      case HSET -> {
        return maybe(
            kvstore.hset(a[0].getBytes(), a[1].getBytes(), a[2].getBytes()), "Out of memory.");
      }
      case INCR -> {
        return incr(kvstore, a[0].getBytes(), 1);
      }
      case INTERNAL_SLEEP -> {
        try {
          Thread.sleep(Long.parseLong(a[0]));
        } catch (InterruptedException e) {

        }
      }
      case LPOP -> {
        byte[] v = kvstore.lpop(a[0].getBytes());
        System.out.println(v == null ? "" : new String(v));
      }
      case LPUSH -> {
        return maybe(kvstore.lpush(a[0].getBytes(), a[1].getBytes()), "Out of memory.");
      }
      case LRANGE -> {
        int start = Integer.parseInt(a[1]);
        int stop = Integer.parseInt(a[2]);
        for (byte[] v : kvstore.lrange(a[0].getBytes(), start, stop)) {
          System.out.println(new String(v));
        }
      }
      case MGET -> {
        for (String k : a) {
          byte[] v = kvstore.get(k.getBytes());
          System.out.println(v == null ? "" : new String(v));
        }
      }
      case MSET -> {
        if (a.length % 2 > 0) {
          System.err.println("usage: MSET " + command.name().usage);
          return false;
        }
        for (int i = 0; i < a.length; i += 2) {
          if (kvstore.set(a[i].getBytes(), a[i + 1].getBytes())) {
            System.out.println("OK");
          } else {
            System.err.println("Out of memory.");
            return false;
          }
        }
      }
      case RANGE -> {
        // Convert literal "" to empty string to signify an open bound
        String start = a[0].equals("\"\"") ? "" : a[0];
        String end = a[1].equals("\"\"") ? "" : a[1];
        for (byte[] k : kvstore.range(start.getBytes(), end.getBytes())) {
          System.out.println(new String(k));
        }
        System.out.println("END");
      }
      case RPUSH -> {
        return maybe(kvstore.rpush(a[0].getBytes(), a[1].getBytes()), "Out of memory.");
      }
      case SET -> {
        if (!kvstore.set(a[0].getBytes(), a[1].getBytes())) {
          System.err.println("Out of memory.");
          return false;
        }
        System.out.println("OK");
      }
      case TTL -> {
        System.out.println(kvstore.ttl(a[0].getBytes()));
      }
      default -> {}
    }
    return true;
  }

  private static boolean maybe(boolean success, String message) {
    if (success) {
      System.out.println("OK");
    } else {
      System.err.println(message);
    }
    return success;
  }

  private static boolean incr(KVStore kvstore, byte[] k, long n) {
    Long v = kvstore.incr(k, n);
    if (v == null) {
      System.err.println("Invalid value or out of memory.");
      return false;
    }

    System.out.println(v);
    return true;
  }
}
