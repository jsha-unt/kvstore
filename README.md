# kvstore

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
