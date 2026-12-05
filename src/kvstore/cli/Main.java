package kvstore.cli;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import kvstore.lib.KVStore;

public final class Main {
  public static void main(String[] args) throws Exception {
    KVStore kvstore = new KVStore();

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

  private static boolean run(KVStore kvstore, String[] words) {
    Command command;
    try {
      command = Command.parse(words);
    } catch (Exception e) {
      System.err.println(e.getMessage());
      return false;
    }

    String[] a = command.args();
    switch (command.name()) {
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
      case GET -> {
        byte[] v = kvstore.get(a[0].getBytes());
        System.out.println(v == null ? "" : new String(v));
      }
      case INTERNAL_SLEEP -> {
        try {
          Thread.sleep(Long.parseLong(a[0]));
        } catch (InterruptedException e) {

        }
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
}
