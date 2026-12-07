# kvstore

This is a simple in-memory key-value store with a replayable log.
I used the Java Foreign Memory API just to get experience with it and some of the newer Java syntax.

The in-memory store is a 10 MiB off-heap arena. Items are organized in a simplified [treap](https://nrk.neocities.org/articles/simple-treap) data structure. Each item has a 24-byte header followed by an optional expiration time if the expires flag is set, the key, the value, and then padding to an 8-byte alignment. A full item is laid out like this in memory:

```
0          8      12     16     20     24
┌──────────┬──────┬──────┬──────┬──────┬──────────┬─────┬───────┬─────┐
│links+flag│ hash │ xmin │ xmax │ lens │[expires] │ key │ value │ pad │
└──────────┴──────┴──────┴──────┴──────┴──────────┴─────┴───────┴─────┘
```

`links+flag` is a 28-bit left pointer, a 28-bit right pointer, and 8 flag bits. The only flag bits used are:
- bit 0 indicates a string type (0) or a list type (1). All operations are internally backed by one of these two types.
- bit 3 indicates whether the item has an expiration time.

`hash` is a hash of the key which doubles as the treap node priority.

`lens` is a 1-byte key length and a 3-byte value length. Keys are limited to 255 bytes, and values are limited to under 16 MiB.

xmin and xmax are used in a very simple transaction scheme. Since access is limited to a single client performing a single operation, we just store the currently executing transaction in xmin (for new items) or xmax (for item removals). Then if the transaction is aborted, we can go back and remove the new items and reverse the removals.

## Build

```bash
docker build -t kvstore .
```

## Usage

```bash
touch data.db
docker run -i --rm -v "$PWD/data.db:/data/data.db" kvstore HELP
```

## Testing

The build step already runs the tests.

```bash
docker build -t kvstore .
```

To run with gradebot, it is easier to extract the jar from the image and run gradebot on the jar directly.
This requires JDK 22 or later.

```bash
docker build -t kvstore .
id=$(docker create kvstore)
mkdir -p target
docker cp "$id:/kvstore.jar" target/kvstore-0.1.0.jar
docker rm "$id"
./gradebot/gradebot project-1 --dir . --run "java -jar target/kvstore-0.1.0.jar"
```
