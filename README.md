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
