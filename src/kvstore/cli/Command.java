package kvstore.cli;

import java.util.Arrays;

record Command(Name name, String[] args) {
  enum Name {
    ABORT(0, 0, ""),
    BEGIN(0, 0, ""),
    COMMIT(0, 0, ""),
    DECR(1, 1, "<key>"),
    DEL(1, 1, "<key>"),
    EXISTS(1, 1, "<key>"),
    EXPIRE(2, 2, "<key> <seconds>"),
    EXIT(0, 0, ""),
    FLUSHDB(0, 0, ""),
    GET(1, 1, "<key>"),
    HELP(0, 0, ""),
    HGET(2, 2, "<key> <field>"),
    HGETALL(1, 1, "<key>"),
    HSET(3, 3, "<key> <field> <value>"),
    INCR(1, 1, "<key>"),
    INTERNAL_SLEEP(1, 1, "<milliseconds>"),
    LPOP(1, 1, "<key>"),
    LPUSH(2, 2, "<key> <value>"),
    LRANGE(3, 3, "<key> <start> <stop>"),
    MGET(1, 64, "<key> [<key>]*"),
    MSET(2, 128, "<key> <value> [<key> <value>]*"),
    RANGE(2, 2, "<start> <end>"),
    RPUSH(2, 2, "<key> <value>"),
    SET(2, 2, "<key> <value>"),
    TTL(1, 1, "<key>");

    final int min;
    final int max;
    final String usage;

    Name(int min, int max, String usage) {
      this.min = min;
      this.max = max;
      this.usage = usage;
    }
  }

  static Command parse(String[] words) throws Exception {
    if (words.length == 0) {
      throw new Exception("missing command");
    }
    String word = words[0];
    Name name;
    try {
      name = Name.valueOf(word);
    } catch (IllegalArgumentException e) {
      throw new Exception("unknown command: " + word);
    }
    String[] args = Arrays.copyOfRange(words, 1, words.length);
    if (args.length < name.min || args.length > name.max) {
      throw new Exception("usage: " + name + " " + name.usage);
    }
    return new Command(name, args);
  }
}
