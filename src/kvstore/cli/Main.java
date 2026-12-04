package kvstore.cli;

import kvstore.lib.KVStore;

public final class Main {
  public static void main(String[] args) {
    KVStore kvstore = new KVStore();

    Command command;
    try {
      command = Command.parse(args);
    } catch (Exception e) {
      System.err.println(e.getMessage());
      System.exit(1);
    }
  }
}
