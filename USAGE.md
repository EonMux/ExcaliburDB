# ExcaliburDB Usage Guide

A disk-backed search engine for document corpora: BM25 over its own inverted index on every
node, vector search fused with it on a node that has an embedding model, and LLM-based relevancy
scoring on top.

## TL;DR — Quick Start

```bash
# 1. Build the fat JAR
./gradlew :excalibur-api:shadowJar

# 2. Set your LLM API key for the hosted default endpoint (optional: without a model the node
#    answers from BM25; a local Ollama/vLLM/TGI server needs no key - see "Keyless local models")
export EXCALIBUR_LLM_API_KEY=sk-your-openai-key

# 2b. Allow-list the directory you want indexed. Empty means DISABLED, not unrestricted,
#     so without it, step 4 is answered with 403.
cp excalibur.properties.example excalibur.properties
echo 'excalibur.ingest.allowed-roots=/absolute/path/to/docs' >> excalibur.properties

# 3. Run the server (listens on :8080)
java --enable-native-access=ALL-UNNAMED \
     --add-modules=jdk.incubator.vector \
     -jar excalibur-api/build/libs/excalibur.jar

# 4. Register a source to index (in another terminal)
curl -X POST http://localhost:8080/v1/ingest \
  -H "Content-Type: application/json" \
  -d '{
    "source_type": "filesystem",
    "config": {
      "source_id": "my-docs",
      "root_path": "/absolute/path/to/docs",
      "included_extensions": [".txt", ".md"]
    }
  }'

# 5. Query — just send the raw text; the server embeds it server-side
curl -X POST http://localhost:8080/v1/query \
  -H "Content-Type: application/json" \
  -d '{
    "query": "how does the system handle concurrent writes?",
    "top_k": 10,
    "timeout_ms": 5000,
    "enable_llm_scoring": true
  }'

# 6. Check health/stats
curl http://localhost:8080/health
curl http://localhost:8080/v1/stats
```

---

## Table of Contents

1. [Requirements](#requirements)
2. [Installation](#installation)
3. [Running the Server](#running-the-server)
4. [Configuration](#configuration)
5. [HTTP API Reference](#http-api-reference)
6. [Ingesting Data](#ingesting-data)
7. [Querying](#querying)
8. [Monitoring & Operations](#monitoring--operations)
9. [Troubleshooting](#troubleshooting)
10. [Programmatic Usage](#programmatic-usage-jvm-embedded)

---

## Requirements

- **Java 22 or later.** The storage engine is built on the Foreign Function & Memory API, final
  from Java 22 (a preview API in 21, which cannot run it). The classes are compiled for 22, and
  any later release runs them; 25, the current long-term-support release, is what the container
  image runs.
- **Gradle 9.9.4** — supplied by the wrapper, whose distribution checksum is pinned in `gradle/wrapper/gradle-wrapper.properties`. It runs on any JDK from 17, and the build compiles with JDK 22, downloading it when the machine has none.
- ~2 GB heap for typical workloads. The server sets **no** default heap size — pass `-Xmx` yourself.
  (`-Xmx2g` appears in the build only for the test JVM.) Size it deliberately: Lucene's inverted
  index works on the heap while the vector and graph columns are memory-mapped outside it, so both
  budgets are real and they compete for the same machine.
- An **OpenAI-compatible model endpoint** if you want embeddings or relevancy scoring: a hosted
  one with its API key, or a local Ollama, vLLM or TGI server, which needs none

## Installation

```bash
# Clone and enter the repo
cd ExcaliburDB

# Build everything and run tests
./gradlew build

# Build the fat JAR only (output: excalibur-api/build/libs/excalibur.jar)
./gradlew :excalibur-api:shadowJar

# Build without tests (faster)
./gradlew build -x test

# Build an installable distribution: the jar, its start scripts and nothing else needed
# (output: excalibur-api/build/install/excalibur-api/)
./gradlew :excalibur-api:installDist

# The same thing as an archive, for shipping to a host
./gradlew :excalibur-api:distTar    # or :distZip
```

**Prefer the distribution to the bare fat JAR for anything but a quick try.** A plain
`java -jar excalibur.jar` needs `--add-modules=jdk.incubator.vector` on every invocation, for the
SIMD distance kernels, which without it fall back to scalar arithmetic without a word and make
every search several times slower. `--enable-native-access=ALL-UNNAMED` is for the Foreign
Function & Memory calls the storage engine makes; the fat jar's manifest grants it already, but
on a classpath launch the JVM warns at the first such call without it. The generated
`bin/excalibur-api` carries both, along with the out-of-memory flags — a heap dump written to
the working directory, then an exit rather than a JVM limping on — so the launch cannot be got
wrong. Start it from a working directory that is not the data directory, or add
`-XX:HeapDumpPath=<dir>` to `JAVA_OPTS`, which is applied after the defaults and so wins: a dump
is the size of the heap, and in the data directory it is a file every snapshot has to leave out
and every check has to explain.

```bash
excalibur-api/build/install/excalibur-api/bin/excalibur-api --config /etc/excalibur.properties
```

`JAVA_OPTS` is passed through for anything extra (heap sizing, JMX), and `EXCALIBUR_*`
environment variables work the same way they do for the jar.

## Running the Server

### Basic run

```bash
java --enable-native-access=ALL-UNNAMED \
     --add-modules=jdk.incubator.vector \
     -jar excalibur-api/build/libs/excalibur.jar
```

The server listens on port **8080**, on loopback only (`127.0.0.1`). Reaching it from another
host means setting `excalibur.api.bind-address` — and a non-loopback bind is refused without TLS
unless `excalibur.api.allow-plaintext` says otherwise, because the bearer token would otherwise
cross the network in the clear.

### With a custom config file

Place `excalibur.properties` in the working directory, or pass it explicitly:

```bash
java --enable-native-access=ALL-UNNAMED \
     --add-modules=jdk.incubator.vector \
     -jar excalibur.jar --config /path/to/excalibur.properties
```

### Override the port

```bash
EXCALIBUR_PORT=9090 java --enable-native-access=ALL-UNNAMED \
     --add-modules=jdk.incubator.vector \
     -jar excalibur.jar
```

### Via Gradle (development)

```bash
./gradlew :excalibur-api:run
```

### As a supervised service

There is no packaged unit file, because the distribution is a plain directory and a service
manager wants its own paths. A minimal systemd unit is:

```ini
[Unit]
Description=ExcaliburDB
After=network.target

[Service]
ExecStart=/opt/excalibur/bin/excalibur-api --config /etc/excalibur/excalibur.properties
Environment=EXCALIBUR_DATA_DIR=/var/lib/excalibur/data
Environment=EXCALIBUR_API_AUTH_TOKEN=...
WorkingDirectory=/var/lib/excalibur
User=excalibur
# The node drains in-flight queries and closes storage durably on SIGTERM; give it room to:
# excalibur.api.shutdown-timeout-seconds (30 by default) plus 10.
KillSignal=SIGTERM
TimeoutStopSec=40
Restart=on-failure

[Install]
WantedBy=multi-user.target
```

Read the token from a file with `EnvironmentFile=` rather than inlining it: `Environment=` lines
are world-readable through `systemctl show`.

### In a container

```bash
docker build -t excalibur .

docker run -d --name excalibur \
  -p 8080:8080 \
  -v excalibur-data:/var/lib/excalibur \
  -v excalibur-diagnostics:/var/lib/excalibur-diagnostics \
  -e EXCALIBUR_API_BIND_ADDRESS=0.0.0.0 \
  -e EXCALIBUR_API_AUTH_TOKEN="$TOKEN" \
  -e EXCALIBUR_API_ALLOW_PLAINTEXT=true \
  -e EXCALIBUR_LLM_API_KEY="$OPENAI_API_KEY" \
  --stop-timeout 40 \
  excalibur
```

A node bound to `0.0.0.0` will not start with a token alone: it also needs TLS, or an explicit
statement that something in front of it provides TLS. `EXCALIBUR_API_ALLOW_PLAINTEXT=true` is that
statement, and it is the right one only behind an ingress or sidecar that terminates TLS — without
it, or the TLS keystore settings, the node refuses to start rather than accept the bearer token in
cleartext over the network. To terminate TLS in the node itself, set `EXCALIBUR_API_TLS_KEYSTORE`
and `EXCALIBUR_API_TLS_KEYSTORE_PASSWORD` instead and drop the plaintext variable.

The `Dockerfile` in the repository root builds the shadow jar and runs it on a Temurin 25 JRE as
uid `10001`, with the jar owned by `root` and read-only to the process. Nothing is baked in:

| | |
|---|---|
| Data | `/var/lib/excalibur`, declared as a `VOLUME`. `EXCALIBUR_DATA_DIR` already points at it |
| Reachability | The API binds `127.0.0.1` by default. Serving from outside the container needs `EXCALIBUR_API_BIND_ADDRESS=0.0.0.0`, `EXCALIBUR_API_AUTH_TOKEN`, and either the TLS keystore settings or `EXCALIBUR_API_ALLOW_PLAINTEXT=true` behind something that terminates TLS |
| Secrets | None are in the image. Pass `EXCALIBUR_LLM_API_KEY` at run time, or mount a properties file and point `--config` at it — arguments after the image name reach the application |
| Heap | `-XX:MaxRAMPercentage=60.0`, so the same image is right under any `docker run -m`. Not 75%: segments live in mapped arenas outside the heap, and a heap that crowds out the page cache turns every search into a disk read |
| Heap dumps | Written on an out-of-memory exit to `/var/lib/excalibur-diagnostics`, not the data directory. Mount a volume there to keep one past `docker rm` |
| Operator tools | `excalibur-fsck` and `excalibur-backup` are on the `PATH`. Run them with the node stopped, against the same volume; a repair needs `/var/lib/excalibur-quarantine` mounted, and a snapshot or restore `/var/lib/excalibur-backups` — see below. A repair, snapshot or restore against a volume a node is running on is refused: exit `4` from `excalibur-fsck --repair`, `7` from `excalibur-backup snapshot`, and from `excalibur-backup restore` `4` (the volume is not empty) or, with `--force`, `7` |
| Health | `HEALTHCHECK` runs `/opt/excalibur/bin/excalibur-healthcheck` every 15s, with a 90s start period that covers segment recovery on a large data directory. It probes liveness, `/health`, at the URL the node recorded as `health-url=` in `/var/lib/excalibur/.excalibur-lock` once its listener was bound — so the scheme, port and bind address are always the node's own. Liveness, because a health check drives restarts, and a drained or recovering node is alive. With `tls-client-auth=need`, give it a client certificate through `EXCALIBUR_HEALTHCHECK_CLIENT_CERT` and `EXCALIBUR_HEALTHCHECK_CLIENT_KEY`. `EXCALIBUR_HEALTHCHECK_TIMEOUT` (a positive number of seconds, default 4; anything else fails the check with that reason) bounds each probe's request, and stays under the check's 5s timeout — to allow a slower answer, raise both, Docker's with `--health-timeout` or `healthcheck: timeout:` in a compose file |
| Stop | The JVM is pid 1, so `SIGTERM` reaches the shutdown hook. The hook publishes the chunk index's buffer, which is the tail of an ingestion run, and closes the storage engine. It does all of this within `excalibur.api.shutdown-timeout-seconds` (30 by default). Give it that plus 10: `--stop-timeout 40`, or `terminationGracePeriodSeconds: 40`, and more if you raise the setting |

Bind-mounting a host directory instead of a named volume means `chown 10001:10001` on it first;
the process does not run as root and will not be able to create its catalog otherwise — or build
the image with `--build-arg EXCALIBUR_UID=<uid> --build-arg EXCALIBUR_GID=<gid>` to run it as an
owner the host directory already has. The same goes for the three other directories the image owns for its user — diagnostics, quarantine and
backups. None of the three is a declared `VOLUME`, deliberately: an unmounted declared volume is an
anonymous one, which `docker run --rm` deletes with the container, taking a repair's quarantined
files or a fresh snapshot with it. Mount each one by name when it is used:

```bash
docker stop excalibur

# Check the stopped node's directory; without --repair nothing is written.
docker run --rm -v excalibur-data:/var/lib/excalibur \
  --entrypoint excalibur-fsck excalibur /var/lib/excalibur

# Repair it. The default quarantine is a new directory in /var/lib, which uid 10001 cannot
# create, so the image's own quarantine directory is named and mounted.
docker run --rm -v excalibur-data:/var/lib/excalibur \
  -v excalibur-quarantine:/var/lib/excalibur-quarantine \
  --entrypoint excalibur-fsck excalibur \
  /var/lib/excalibur --repair --quarantine-dir=/var/lib/excalibur-quarantine

# Snapshot it into a backup volume, then verify the image; --deep adds the SHA-256 and the
# fsck checks to the CRC32C pass.
SNAPSHOT=/var/lib/excalibur-backups/$(date +%F)
docker run --rm -v excalibur-data:/var/lib/excalibur \
  -v excalibur-backups:/var/lib/excalibur-backups \
  --entrypoint excalibur-backup excalibur \
  snapshot --data-dir /var/lib/excalibur --out "$SNAPSHOT"
docker run --rm -v excalibur-backups:/var/lib/excalibur-backups \
  --entrypoint excalibur-backup excalibur \
  verify --snapshot "$SNAPSHOT" --deep

# Restore an image over the volume. /var/lib/excalibur is a mount point, which cannot be
# renamed, so restore works inside it; --force because the volume holds a data directory.
docker run --rm -v excalibur-data:/var/lib/excalibur \
  -v excalibur-backups:/var/lib/excalibur-backups \
  --entrypoint excalibur-backup excalibur \
  restore --snapshot /var/lib/excalibur-backups/2026-09-14 --target /var/lib/excalibur --force

docker start excalibur
```

Each of these takes the data directory's lock, so run against a volume whose node is still up, a
repair exits `4` and a snapshot `7`, each naming the node's pid; nothing is written. A restore
checks that its target is empty before it tries the lock, so that the commonest mistake — the
wrong target — leaves nothing behind, and a running node's volume is not empty: it exits `4`
without `--force`, and `7`, naming the pid, with it.
The containers inherit the image's `HEALTHCHECK`, which has no node to ask in them; add
`--no-healthcheck` to a long snapshot or restore if its health status matters to you.

The data and the quarantine are two mounts, which no rename can cross, so `excalibur-fsck` copies
each file it sets aside, forces the copy to disk and compares it byte for byte before removing the
original.

### Taking a node out of rotation

Before a restart, an upgrade, or a manual compaction, tell the load balancer to stop sending
work — `POST /v1/drain` makes `/health/ready` answer `503` while the node keeps serving what it
already has, and `DELETE /v1/drain` puts it back. Point the readiness probe at `/health/ready`,
not `/health`: `/health` answers `200` whatever its `ready` field says, because it is also the
liveness probe and an unready node is not a dead one.

### Shutdown

Send `SIGTERM` (or `Ctrl+C`). The server performs a graceful shutdown, waiting for in-flight queries and stopping the index orchestrator cleanly.

Work that rewrites data is asked to stop at its next safe point rather than interrupted: an on-demand compaction, the erasure sweep, and an erasure request made with `"compact": true` all end without publishing half a rewrite. The chunk lexical index's buffer — the tail of an ingestion run — is published on every shutdown, even when the index's files must stay open. If anything still reading storage outlives its wait, the node logs an ERROR naming it and leaves the storage engine (and, when that is what is still running, the chunk index) open rather than closing them underneath it, which could crash the JVM. The process still exits; the next start replays the write log and loses nothing that was acknowledged.

---

## Configuration

Configuration comes from three sources, each overriding the one before it:

1. Built-in defaults
2. **One** properties file
3. Environment variables prefixed with `EXCALIBUR_`

Step 2 is one file, not a chain. The path is whatever `--config <path>` (or `-c <path>`, or
`--config=<path>`) gives, defaulting to `excalibur.properties` in the working directory, and it is
read from the filesystem only — nothing is looked up on the classpath. A path named with
`--config` that is missing or cannot be read refuses to start, because starting on the built-in
defaults would run a node nobody configured. Only the default path falls back: when there is no
file there at all, the node logs a warning and starts on the built-in defaults and the
environment. A file at the default path that is there but cannot be read refuses to start like a
named one.

The file is `key=value` lines, split at the first `=`. A line whose first character is `#` or `;`
is a comment, and that is the only kind of comment there is: everything after the `=` is the value,
so `excalibur.api.max-top-k=1000   # ceiling` sets the value `1000   # ceiling` and startup refuses
it as not a number. Put comments on their own line. One pair of surrounding `"` or `'` quotes is
stripped from a value.

Three variables are read directly rather than as overrides of a key: `EXCALIBUR_PORT` (the listen
port, taking precedence over `excalibur.api.port`), `EXCALIBUR_DATA_DIR` (the data directory,
default `./data`; there is no property for it) and `EXCALIBUR_LOG_LEVEL` (the root log level,
default `INFO`; blank, or a value that is not a level, is `INFO` with a warning at startup). Two other processes read variables of their own under the same prefix, and the
node ignores them: the MCP server's `EXCALIBUR_URL`, `EXCALIBUR_NAMESPACE` and
`EXCALIBUR_MCP_TIMEOUT_SECONDS` (it also reads `EXCALIBUR_API_AUTH_TOKEN`, as the token it
presents), and the container health check's `EXCALIBUR_HEALTHCHECK_TIMEOUT`,
`EXCALIBUR_HEALTHCHECK_CLIENT_CERT` and `EXCALIBUR_HEALTHCHECK_CLIENT_KEY`. Every other
`EXCALIBUR_` variable is the override of the key it names — including `EXCALIBUR_API_AUTH_TOKEN`,
which is `excalibur.api.auth-token` like any other. One that spells a key the node does not read
in one of its sections, such as `EXCALIBUR_INGEST_CHUNK_TARGET_TOKNS`, is logged at startup as a
warning with the nearest setting it does read; the variables above are never reported that way.
The server and an embedded node given an environment check it alike.

A variable that is set but empty, or only whitespace, overrides nothing. It is ignored with a
warning naming it, and the file's value — or the default, if the file does not set the key —
stands. A compose file that interpolates a variable unset on the host
(`EXCALIBUR_API_AUTH_TOKEN: ${TOKEN}` with no `TOKEN`) delivers exactly that, and copying the
blank over the file's token would start the node with authentication off.

A value that is present but unparseable (a bad number, a non-finite double, an unrecognised
boolean) fails startup naming the key, rather than silently falling back to the default. Blank and
absent values still take the default. Booleans under `excalibur.query.*`, `excalibur.ingest.*`,
`excalibur.llm.*`, `excalibur.shard.*` and `excalibur.graph.*` accept `true`/`1`/`yes`/`on` and
`false`/`0`/`no`/`off`; `excalibur.api.allow-plaintext` and `excalibur.api.tls-enabled` accept only
`true` or `false`. Both are case-insensitive.

A value outside its key's range is refused the same way — the README's
[property table](README.md#configuration-options) gives each range — and so are settings that
contradict each other:

- `excalibur.query.top-k-default` above `excalibur.api.max-top-k`, which would make a request
  that leaves `top_k` out one the node refuses;
- `excalibur.visibility.query-timeout-ms` above `excalibur.api.max-query-timeout-ms`, for the
  same reason with `timeout_ms`;
- `excalibur.query.vector-dimensions` differing from `excalibur.llm.embeddings-dimensions`;
- a count under `excalibur.api.*` (`max-top-k`, `max-query-chars`, `max-result-text-chars`,
  `max-oversampling-factor`, `rate-limit-max-clients`) above `2147483647`, the largest the node
  can hold.

A key the node does not recognise — in the file or the environment — is logged as a warning with
the nearest key it does know, since a misspelt key is a setting the operator believes is in force
and is not.

The command line is held to the same standard. `--config` with no path after it, two `--config`
arguments, or any argument the server does not recognise refuses to start and exits `2`, rather
than starting a node on settings nobody chose. `--config=<path>` is accepted as well as
`--config <path>`, and `excalibur-api --help` (or `-h`, or a bare `help`, anywhere on the line)
prints the arguments and the exit codes without starting anything.

### Environment variable naming

Property keys convert to env vars by uppercasing and replacing `.` / `-` with `_`:

| Property | Environment variable |
|---|---|
| `excalibur.llm.api-key` | `EXCALIBUR_LLM_API_KEY` |
| `excalibur.llm.base-url` | `EXCALIBUR_LLM_BASE_URL` |
| `excalibur.llm.embedding-base-url` | `EXCALIBUR_LLM_EMBEDDING_BASE_URL` |
| `excalibur.llm.chat-api-key` | `EXCALIBUR_LLM_CHAT_API_KEY` |
| `excalibur.query.top-k-default` | `EXCALIBUR_QUERY_TOP_K_DEFAULT` |

Only variables starting with `EXCALIBUR_` are processed — other env vars (`HOME`, `PATH`, etc.) are ignored.

### Common configuration

The most important knobs:

```properties
# LLM. The hosted default needs a key (better supplied as EXCALIBUR_LLM_API_KEY); any other
# OpenAI-compatible server is called without one.
excalibur.llm.api-key=sk-...
# Either spelling works: the clients append /v1/embeddings themselves and a trailing
# /v1 is stripped rather than duplicated.
excalibur.llm.base-url=https://api.openai.com/v1
excalibur.llm.embedding-model=text-embedding-3-small
excalibur.llm.chat-model=gpt-4o-mini
excalibur.llm.embeddings-dimensions=1536
# Set false to skip the corpus embedding pass and keep the chat model: retrieval becomes
# BM25 over the chunk index with the query expanded by the chat model.
excalibur.llm.embeddings-enabled=true
# Set false to keep the embedding pass and make no chat calls at all.
excalibur.llm.chat-enabled=true

# Query
excalibur.query.top-k-default=100
# Must equal excalibur.llm.embeddings-dimensions, the embedding model's native width.
excalibur.query.vector-dimensions=1536
excalibur.query.llm-timeout-ms=60000
# Fuse BM25 with vector search on a node that holds both. false gives vector-only ranking,
# and with it a `score` that is a similarity rather than a fused rank sum.
excalibur.query.hybrid-retrieval=true

# HNSW tuning (accuracy vs. speed)
excalibur.shard.default-ef-construction=128
excalibur.shard.default-ef-search=64

# Circuit breakers (fallback to vector-only when LLM is unavailable). Embeddings and each chat
# caller - relevancy scoring, query expansion, relation extraction, the graph rerank, the graph
# question embedding and the graph build's entity embedding - have one of their own, so an outage
# of one does not stop the others. The graph three are shared by every namespace. Each is
# reported under `breakers` on /v1/stats.
excalibur.llm.failure-threshold=5
excalibur.llm.cooldown-period-ms=60000
```

See [README.md](README.md#configuration-options) for the full property table.

### PDFs and OCR

A PDF is read from its text layer by default, which finds no text on a scanned page. To read
scans too, have the node read PDFs with Indra OCR, which runs inside it - nothing to install:

```properties
excalibur.ingest.pdf-reader=indra
# Indra's model weights carry their own licence, which restricts commercial use:
# https://huggingface.co/datalab-to/indra-ocr/blob/v1.1.0/LICENSE
excalibur.ingest.indra-accept-model-license=true
```

The first PDF downloads the models (76 MB) into `~/.cache/excalibur/indra-ocr/v1.1.0`, each file
checked against a pinned digest; `excalibur.ingest.indra-model-dir` puts them elsewhere. Every PDF
is then indexed as Markdown in reading order: the text layer where it can be trusted, OCR
elsewhere, page headers and footers removed. One conversion reads its pages on every core.

Set it before the first crawl of a large library: changing it later reads every PDF again. See
[PDFs](README.md#pdfs) in the README for the other settings, external converters, and how
failures and re-crawls are handled.

---

## HTTP API Reference

| Method | Path | Auth | Purpose |
|---|---|---|---|
| `GET` | `/health` | none | Liveness probe; always `200` while the process is alive |
| `GET` | `/health/ready` | none | Readiness probe; `200` when this node can serve, `503` when it cannot |
| `GET` | `/metrics` | bearer | Prometheus text exposition, for a scraper |
| `GET` | `/v1/stats` | bearer | Runtime statistics |
| `GET` | `/v1/version` | bearer | Which build and JVM this process is running |
| `POST` | `/v1/drain` | bearer | Report unready, so a load balancer stops choosing this node |
| `DELETE` | `/v1/drain` | bearer | Report ready again |
| `GET` | `/v1/query/status` | bearer | Queries in flight, corpus and graph, with the ids `DELETE /v1/query/{id}` takes |
| `POST` | `/v1/query` | bearer | Search the corpus: BM25, vector, or the two fused, depending on what the node holds |
| `GET` | `/v1/documents` | bearer | Read one chunk's text, by `document_id` |
| `POST` | `/v1/documents/fetch` | bearer | Read the text of a page of chunks |
| `GET` | `/v1/documents/list` | bearer | Which documents this node holds, with their chunk ids; with `document_id`, one document's chunks in order. `404` on a node that keeps no document registry |
| `POST` | `/v1/documents` | bearer | Index documents supplied in the request. `503` on a node with no ingestion pipeline |
| `DELETE` | `/v1/query/{query_id}` | bearer | Cancel an in-progress query, from `/v1/query` or `/v1/graph/query` |
| `POST` | `/v1/ingest` | bearer | Register an ingestion source |
| `PUT` | `/v1/ingest` | bearer | Replace a registered source's configuration, keeping its history and documents |
| `GET` | `/v1/ingest` | bearer | Read back what every source was registered as, or one with `?source_id=` |
| `DELETE` | `/v1/ingest` | bearer | Stop crawling a source, keeping its documents |
| `DELETE` | `/v1/ingest/run` | bearer | Stop the ingestion run in flight, keeping the source registered |
| `GET` | `/v1/ingest/status` | bearer | Per-source ingestion status |
| `POST` | `/v1/reindex` | bearer | Force re-crawl of a registered source |
| `DELETE` | `/v1/reindex` | bearer | Ask a running re-index to stop |
| `GET` | `/v1/reindex/status` | bearer | Per-source re-index status |
| `POST` | `/v1/erasure` | bearer | Remove named documents from the corpus, and withdraw what was extracted from them into the graph |
| `GET` | `/v1/erasure/{request_id}` | bearer | Where one document erasure stands, from its receipt |
| `POST` | `/v1/compact` | bearer | Reclaim the space tombstoned entries still hold, now rather than on the next sweep |
| `DELETE` | `/v1/compact` | bearer | Ask the compaction in progress to stop |
| `GET` | `/v1/compact/status` | bearer | What the last compaction examined, reclaimed and failed on |
| `POST` | `/v1/graph/query` | bearer | Answer a question from the graph, within `timeout_ms` |
| `GET` | `/v1/graph/entities` | bearer | List the served graph's entities, by exact `name` or name `prefix`, a page at a time. `503` while no graph is served |
| `GET` | `/v1/graph/entities/{entity_id}` | bearer | One entity: its name, its degree, and each relation's count in each direction. `404` for an id the served graph does not hold |
| `GET` | `/v1/graph/entities/{entity_id}/edges` | bearer | An entity's edges, filtered by `relation`, `direction` and `as_of`, each with its interval, confidence and provenance |
| `GET` | `/v1/graph/relations` | bearer | The served graph's relation vocabulary, in label order, each with its edge count, a page at a time (`limit`, default 100, at most 500; `cursor`). `503` while no graph is served |
| `POST` | `/v1/graph/facts` | bearer | Stage facts a caller states, as `USER_ASSERTED`, returning their fact ids. `201`; served once the graph is next built |
| `DELETE` | `/v1/graph/facts` | bearer | Retract every asserted fact stating the `subject`, `relation` and `object` given as query parameters. `202`; served until a compaction applies it, which `compact=true` (or a bare `compact`) runs now |
| `DELETE` | `/v1/graph/facts/{fact_id}` | bearer | Retract one asserted fact, by its id. `202`; served until a compaction applies it, which `compact=true` (or a bare `compact`) runs now. `400` when a `subject`, `relation` or `object` is given as well: retract by id or by triple, not both |
| `POST` | `/v1/graph/build` | bearer | Start publishing the facts ingestion has staged as the served graph. `202`; the build runs behind the response. `409` while one is already running |
| `DELETE` | `/v1/graph/build` | bearer | Stop the namespace's build in progress, whether `POST` or the node's automatic build started it. It publishes nothing; the namespace keeps the graph it had. See [Stop a graph build](#stop-a-graph-build) |
| `GET` | `/v1/graph/build/status` | bearer | What the build is doing, what the last one published, whether the served graph is behind what is staged, and what the node's automatic build is doing about it |
| `POST` | `/v1/graph/erasure` | bearer | Record an obligation to erase, and compact when it is due. `404` for an entity, by name or `entity_id`, that nothing in the namespace holds, and nothing is recorded. `400` for both `entity_id` and `entity_name`, which could name different entities |
| `GET` | `/v1/graph/erasure` | bearer | The namespace's outstanding and recently discharged erasure obligations, a page at a time (`state`, `limit`, default 100, at most 1000; `cursor`) |
| `GET` | `/v1/graph/erasure/{request_id}` | bearer | Where one graph erasure obligation stands, in the namespace the header names |
| `GET` | `/v1/graph/namespaces` | bearer | The namespaces on disk, a page at a time (`limit`, default 100, at most 1000; `cursor`): whether each is open, whether it has built a graph, what it has staged, whether its graph is behind that, and what it still owes |
| `PUT` | `/v1/graph/namespaces/{namespace}` | bearer | Create a namespace. `201` when created, `200` when it already existed; `429 namespace_limit_reached` past `excalibur.graph.max-namespaces` |
| `DELETE` | `/v1/graph/namespaces/{namespace}` | bearer | Remove a namespace entirely - its graph, its staged facts and its erasure log. Irreversible; `409` for `shared` |

All request/response bodies are JSON. Request size limit: **1 MB**, and a body over it is refused with `413` by every endpoint that reads one - split the payload rather than retrying it. The `GET` routes read no body, and neither do `POST` and `DELETE /v1/drain`,
`DELETE /v1/query/{query_id}`, `DELETE /v1/compact`,
`PUT` and `DELETE /v1/graph/namespaces/{namespace}`, `DELETE /v1/graph/build`,
`POST /v1/graph/build` or `DELETE /v1/graph/facts`, so none of them ever produces a `413`.

A method a registered path does not serve is answered `405` on every path, and it is answered
before authentication: the `405` is a routing answer, decided by the path and the method alone, so
it tells an anonymous caller nothing a token would protect — the route table above already says
which methods each path takes. It is still charged, against the read budget, so an anonymous
caller cannot spend routing decisions at line rate for free. Every `405` carries an `Allow` header
naming the methods the path does serve, and `"code": "method_not_allowed"`. That holds for the
single-method routes as much as for the ones that answer two or three methods: `GET /health`,
`GET /health/ready`, `GET /v1/stats`, `GET /metrics`, `GET /v1/version`, `GET /v1/query/status`,
`DELETE /v1/ingest/run`, `GET /v1/ingest/status`, `GET /v1/documents/list`,
`GET /v1/reindex/status`, `POST /v1/erasure`, `GET /v1/erasure/{request_id}`,
`GET /v1/compact/status`, `POST /v1/graph/query`, `GET /v1/graph/entities` and every path beneath
it, `GET /v1/graph/relations`, `GET /v1/graph/build/status`, `POST` and `GET /v1/graph/erasure` and
`GET /v1/graph/erasure/{request_id}` each answer any other method with `405` rather than `401`, and a wrong method on a mutating route
costs a read, not a mutation. A collection and its members are separate paths with separate
methods: `/v1/query` serves `POST` and `/v1/query/{query_id}` serves `DELETE`, so `DELETE /v1/query`
with no id is a `405` naming `POST`; `/v1/erasure` serves `POST` and its members `GET`;
`/v1/graph/erasure` serves `POST` and `GET` (the listing) and its members `GET`; `/v1/graph/facts` serves `POST` and `DELETE` (by subject, relation and object) and
`/v1/graph/facts/{fact_id}` serves `DELETE`;
`/v1/graph/namespaces` serves `GET` and `/v1/graph/namespaces/{namespace}` serves `PUT` and
`DELETE`, so a `DELETE` of the collection or a `GET` of one namespace is a `405` as well. A path
that is not registered at all — including anything deeper than one segment beneath a collection —
is `404`. `HEAD` is not served on any route and is answered `405` like any other method a path does
not take.

Four routes that change what is registered — `POST /v1/ingest`, `PUT /v1/ingest`,
`DELETE /v1/ingest` and `POST /v1/erasure` — answer `503` when the change could not be recorded
in the source catalog.
The registration itself is refused in that case rather than applied in memory alone: a source
this node is crawling and has no record of is one that silently stops being crawled at the next
restart.

A field of the wrong JSON type is a `400` naming the field, never a silent default. `{"top_k":
"ten"}` on `/v1/query`, `{"document_ids": "a.md"}` on `/v1/erasure`, `{"source_id": 42}` on
`DELETE /v1/ingest` or `DELETE /v1/ingest/run`, and `{"query": 7}`, `{"context_entities": "Ada"}`
or `{"as_of": 2019}` on `/v1/graph/query` are each refused with the reason in the body rather than
read as though the field had been left out — a request answered `200` after quietly discarding half of
what it said is the failure worth avoiding, and on `/v1/erasure` it is the difference between
removing one document and removing a whole source. An explicit `null` is the exception and means
exactly what omitting the field means, because that is what most encoders emit for an unset
optional value.

`X-Excalibur-Namespace` names the graph namespace a request belongs to. It is read by the
`/v1/graph/*` routes and by `POST /v1/ingest`, which binds the registered source to that namespace
for the life of the registration — every document it crawls is staged there. Naming a namespace
that does not exist creates it, unless `excalibur.graph.require-explicit-namespaces` is on: then
only `PUT /v1/graph/namespaces/{namespace}` creates one, and every other route answers a name
nobody created with `404 namespace_not_found`, so a typo cannot become a tenant. Either way the
node holds at most `excalibur.graph.max-namespaces` of them besides `shared`, and refuses another
with `429 namespace_limit_reached`. A request that fails creates no namespace: one is created only
once the request is known to succeed, so a duplicate registration, a replacement naming another
namespace, a build refused during shutdown or a malformed body leaves no tenant behind.
`PUT /v1/ingest` reads it too, and refuses with `409 source_namespace_mismatch` a replacement that
names a namespace other than the one the source was registered in. A node holds one
corpus, so every other `/v1` route answers `400` when a request names a namespace rather than
quietly serving the shared index — set the header to `shared` or leave it off. The probes and node-level routes (`/health`, `/health/ready`, `/metrics`,
`/v1/version`, `/v1/drain`) ignore it. A namespace is not a security boundary: the node has one
bearer token, which reaches every namespace and the whole corpus, so tenants that must not see each
other belong on separate nodes. See [Namespaces](README.md#namespaces) for what a namespace holds.

The `/v1/graph/*` routes are documented in the README, under
[Graph Examples](README.md#graph-examples) for the request and response shapes. They are named
here so the surface is complete in one table; the shapes are kept in one place rather than two so
they cannot disagree. [Reading the graph by entity](README.md#reading-the-graph-by-entity) covers
the entity listings, their cursors and filters, and
[Stating facts](README.md#stating-facts) covers asserting and retracting facts: what a fact id is,
why a stated fact is not served until the next build, and why a retracted one is served by the
graph already published until a compaction applies the retraction, though no build publishes it
again.

### Error codes

Every error response — any status of `400` or above whose body is an error — is a JSON object with
two members a client can rely on, plus whatever a route adds beside them:

```json
{"error": "Source not found: project-docs", "code": "source_not_found"}
```

`error` is prose for a person, and its wording may change between releases. `code` is for a
program: a snake_case name that is never reworded or reused for a different cause, so branch on
`code` (and the status), never on `error`. Members a route adds — the `candidates` of an ambiguous
graph erasure, the `namespace` of a refused drop — are kept alongside. The probes are the exception
by design: a `503` from `/health/ready` is a readiness report (`{"ready": false, "failed": [...]}`),
not an error, and carries no `code`.

A route that cannot tell causes apart answers with the default for its status; a route that can
names the cause. A client that does not recognise a code should fall back to the status's default
below, because new specific codes may be added.

| Code | Status | Meaning |
|---|---|---|
| `invalid_request` | 400 | Malformed body, missing field, field of the wrong type or out of range. The default for `400` |
| `invalid_namespace` | 400 | `X-Excalibur-Namespace`, or a namespace in a path, is not a legal namespace id |
| `namespace_not_accepted` | 400 | `X-Excalibur-Namespace` named a tenant on a route that serves the shared corpus |
| `unauthorized` | 401 | Missing or wrong bearer token |
| `target_not_allowed` | 403 | An ingest `root_path` or `base_url` outside the allow-lists |
| `not_found` | 404 | No such path, or nothing under the name the request gave. The default for `404` |
| `source_not_found` | 404 | No source is registered under that `source_id` |
| `query_not_found` | 404 | No query in flight has that id |
| `namespace_not_found` | 404 | No namespace by that name exists — including one that must be created with `PUT /v1/graph/namespaces/{namespace}` first |
| `entity_not_found` | 404 | No entity in the namespace has that name or `entity_id`, or the served graph holds no entity with that id |
| `fact_not_found` | 404 | No asserted fact in the namespace has that `fact_id`, or states that subject, relation and object |
| `erasure_not_found` | 404 | No erasure receipt or graph erasure request has that id - never issued, or older than the receipts kept |
| `method_not_allowed` | 405 | The path exists and does not serve this method; the `Allow` header lists the ones it does |
| `conflict` | 409 | The request conflicts with the node's current state. The default for `409` |
| `source_exists` | 409 | A source is already registered under that `source_id` |
| `source_kind_conflict` | 409 | The `source_id` belongs to the other kind of source — a crawl versus documents supplied directly |
| `source_busy` | 409 | `PUT /v1/ingest` while a crawl or re-index of the source is running; replace it once that ends. A source-scoped `POST /v1/erasure` whose wait for a run of the source ran out; nothing was erased, repeat it |
| `source_namespace_mismatch` | 409 | `PUT /v1/ingest` names a namespace other than the one the source was registered in |
| `reindex_in_progress` | 409 | A re-index of that source is already running; poll its status instead |
| `compaction_in_progress` | 409 | A compaction is already running |
| `build_in_progress` | 409 | A graph build is already running |
| `ambiguous_entity` | 409 | A name matches more than one entity; `candidates` lists their ids |
| `namespace_protected` | 409 | The `shared` namespace cannot be dropped |
| `payload_too_large` | 413 | The body is over the 1 MB limit |
| `unprocessable` | 422 | Well formed, and cannot be served as asked |
| `rate_limited` | 429 | The caller's read or mutate budget is spent; wait `Retry-After` seconds |
| `source_limit_reached` | 429 | The node holds `excalibur.ingest.max-sources` sources already. Clears when one is removed, not with time |
| `namespace_limit_reached` | 429 | The node holds `excalibur.graph.max-namespaces` namespaces already. Clears when one is dropped, not with time |
| `internal_error` | 500 | The node failed; the reason is in its log, never in the body |
| `unavailable` | 503 | The node cannot serve this now. The default for `503` |
| `not_configured` | 503 | The node was started without what the operation needs — an embedding client or lexical index, an ingestion pipeline, a reindexer |
| `graph_not_served` | 503 | No graph has been built for this namespace yet; `POST /v1/graph/build` |
| `saturated` | 503 | Every permit for the work is taken; retry with backoff |
| `shutting_down` | 503 | The node is shutting down and refuses new work; retry against another node |
| `catalog_unavailable` | 503 | A registration change could not be recorded in the source catalog, so it was not applied |
| `client_error` | other 4xx | Any other client error |
| `server_error` | other 5xx | Any other server error |

### Authentication

Authentication is off until a token is configured, which is why the examples in this guide carry no
`Authorization` header. Set one and every path except `/health` and `/health/ready` then requires
it — for every method the path serves; a method it does not serve is the unauthenticated `405`
described above:

```bash
export EXCALIBUR_API_AUTH_TOKEN='...'
curl -H "Authorization: Bearer $EXCALIBUR_API_AUTH_TOKEN" ...
```

There is no default token and none is compiled in, and the startup log warns for as long as none is
set. That default is safe only because it is paired with the bind policy: the server binds
`127.0.0.1` unless told otherwise, and refuses to start on a non-loopback address without a token
rather than serving the world by accident. `/health` and `/health/ready` are exempt because the
infrastructure that reads them - a kubelet, a service mesh, a cloud load balancer's target-group
health check - is frequently not yours to configure and several of those cannot attach an
Authorization header at all. Both are still rate limited.

`/metrics` is **not** exempt, deliberately. Its consumer is a scraper you do configure, every
scraper supports a bearer token, and the exposition names disk capacity, corpus size, segment
counts and error rates. Because authentication is off until a token is set, a development node
still scrapes with no setup; a node that has a token can close the route, which it could never do
if the route were public.

Reads and mutations have separate rate-limit budgets; exceeding either returns `429` with
`Retry-After`.

Budgets are per caller, keyed on the address the request arrives from. Behind a reverse proxy that
address is the proxy's and every caller shares one budget, so list the proxy in
`excalibur.api.trusted-proxies` to have its `X-Forwarded-For` read instead.

### TLS

The examples here use `http://localhost:8080`, which is the loopback default. Serving anything else
requires TLS as well as a token — a bearer token over cleartext is a credential on the wire in every
request:

```bash
export EXCALIBUR_API_TLS_KEYSTORE_PASSWORD='...'
```

```properties
excalibur.api.bind-address=0.0.0.0
excalibur.api.tls-keystore=/etc/excalibur/server.p12
```

Every URL then becomes `https://`. If TLS is terminated in front of this process, set
`excalibur.api.allow-plaintext=true` to say so; the server will not otherwise bind a non-loopback
address in cleartext. See the README for the full key list, including mutual TLS.

The graph routes are registered on every node. A node that has never run a build answers
`/v1/graph/query` with `503` naming the build as what is missing — not `404`, which would say the
node cannot do this at all.

---

## Ingesting Data

Register a source with `POST /v1/ingest`. Ingestion runs in the background after registration.

A registration lasts until it is cancelled, not until the process ends: it is written to
`<data dir>/source-catalog` before the response is sent, and a restarted node puts every record
back on the re-crawl schedule without crawling it on the way up. Each source's interval runs on
from its last crawl that ran to its end, as recorded in `<data dir>/source-status`, so restarting
a node does not postpone its re-crawls; a source whose interval passed while the node was down,
or whose first crawl the restart cut short, is re-crawled at the first check after startup, about
a minute in, one source after another. Only `DELETE /v1/ingest` or a source-scoped erasure
removes it.
Registrations are restored through the same allow-lists a fresh request would meet, so a source
whose root or host is no longer permitted is left on the catalog and not crawled, with a warning
naming it at startup — allow the target again, or `DELETE /v1/ingest` to cancel it for good.

### Filesystem source

**Request**

```bash
curl -X POST http://localhost:8080/v1/ingest \
  -H "Content-Type: application/json" \
  -d '{
    "source_type": "filesystem",
    "config": {
      "source_id": "project-docs",
      "root_path": "/home/user/projects/docs",
      "included_extensions": [".txt", ".md", ".json"],
      "excluded_directories": [".git", "node_modules", "build"]
    }
  }'
```

**Required:** `source_id`, `root_path` — a directory inside one of the allowed ingest roots once
links are followed. A relative path is resolved against the node's working directory, and is
accepted if it lands inside an allowed root like any other; an absolute path is what reads the same
wherever the node was started.

**Optional**, all of them filesystem-only:

| Field | Type | Default | Meaning |
|-------|------|---------|---------|
| `included_extensions` | array of string | _(all)_ | Only files with one of these extensions are indexed. An empty list reads every file, as leaving it out does |
| `excluded_directories` | array of string | `.git`, `.svn`, `.hg`, `node_modules`, `target`, `build`, `.idea`, `.vscode` | Directory names the walk does not enter, anywhere under the root, compared without regard to case. Nothing inside one is read, so its size costs nothing and a link cycle in it cannot abort the crawl. It names directories only: a file called `build` is still indexed. Supplying this **replaces** the default list |
| `max_depth` | integer | 100 | Directory levels below the root to descend, 1 to 1000 |
| `follow_symlinks` | bool | `false` | Whether the walk descends through symbolic links. A link whose real target lies outside the root is skipped whatever this is set to, so a link cannot be used to read a directory the allow-list does not permit |
| `include_hidden` | bool | `false` | Whether dot-files are indexed. While `false`, the walk does not enter a dot-directory either, so `.config/notes.md` is left out with its directory. The root itself is never judged: registering `~/.notes` indexes what is in it |
| `max_file_bytes` | integer | 1073741824 | Largest single file read, 1 byte to 1 GiB — the [largest document the node indexes](#document-size-limits). A file that is not a PDF is held to 100 MiB whatever this says, and a PDF to a quarter of the node's heap. A larger file is listed but never read, so it is neither indexed nor truncated; it counts in `documents_failed` |
| `charset` | string | UTF-8 | The encoding a file is read in when it carries no byte-order mark, by any name or alias the JVM knows (`windows-1252`, `latin1`, `UTF-16LE`). A file that does carry a mark is read in the encoding the mark names, whatever is declared here: the mark was written by the program that encoded that file, the declaration by someone describing the whole directory. An unknown name is a `400`, never a quiet fall-back to UTF-8, and the name is stored and read back in its canonical form |

A value outside its range is answered `400` rather than clamped: clamping would register the
source and then crawl to a depth or a size the caller did not ask for, which reads back as a
crawl that stopped early for no stated reason. An explicit `null` is the same as leaving the field
out, on this route and the HTTP one below: the default applies.

**Response — `200 OK`**

```json
{
  "source_id": "project-docs",
  "source_type": "filesystem",
  "status": "registered"
}
```

### HTTP source (web crawler)

**Request**

```bash
curl -X POST http://localhost:8080/v1/ingest \
  -H "Content-Type: application/json" \
  -d '{
    "source_type": "http",
    "config": {
      "source_id": "docs-site",
      "base_url": "https://example.com/docs"
    }
  }'
```

**Required:** `source_id`, `base_url`

**Optional**, all of them HTTP-only:

| Field | Type | Default | Meaning |
|-------|------|---------|---------|
| `max_depth` | integer | 3 | Link hops followed from the base URL, 0 to 1000 |
| `max_documents` | integer | 10000 | Pages fetched before the crawl stops, 1 to 10000000. A crawl that stops here has not listed the whole site, so it is a [gap in the listing](#pages-whose-links-cannot-be-read): a re-crawl keeps the indexed pages it did not reach rather than removing them |
| `max_response_bytes` | integer | 10485760 | Largest response body held, 1 byte to 1 GiB — the [largest document the node indexes](#document-size-limits). A body that is not a PDF is held to 100 MiB whatever this says, and a PDF to a quarter of the node's heap, or an eighth (never below 100 MiB) when the server does not state its `Content-Length`, since such a body is held twice while it is gathered. A larger body fails that page's document; it is never truncated, and one whose stated length is over the bound is refused before it is read |
| `timeout_seconds` | integer | 30 | Budget for one request, 1 to 600 |
| `included_path_patterns` | array of string | _(all)_ | A URL path must contain one of these substrings to be crawled. Plain substrings, not globs or regexes |
| `excluded_path_patterns` | array of string | `/api`, `/admin`, `/login`, `/logout` | A URL path containing one of these is skipped. Supplying this **replaces** the default list, and `[]` clears it |
| `user_agent` | string | `ExcaliburDB/1.0` | How the crawl identifies itself. At most 200 characters and no control characters: a carriage return or newline would end the header and turn the rest of the value into headers this node never agreed to send |
| `crawl_delay_ms` | integer | `excalibur.ingest.crawl-delay-ms` (200) | The gap left between two requests to the host, 0 to 60000. The node takes the larger of this and its own setting, so a registration can ask to be gentler than the deployment requires and never quicker; `0` therefore reads as "no preference", not "crawl flat out" |
| `respect_robots_txt` | boolean | `true` | Whether the crawl reads each origin's `robots.txt` and leaves out what it disallows. `null` or absent is `true`, and so is a registration recorded before the field existed. Set `false` only for a site whose owner has agreed to be crawled regardless. See [robots.txt](#robotstxt) below |

The walk is sequential and makes two requests per page — one to read its links, one to fetch it —
and every one of them, redirect hops included, waits out the gap above. A crawl left unpaced asks
a host for pages as fast as it will answer them, up to the ten million `max_documents` allows.

The crawl stays on the base URL's host **and under its path** regardless of any of these. A URL is
crawled only if its path begins with the path of `base_url`, compared as plain text before the
path patterns above are applied: `https://example.com/docs` admits `/docs`, `/docs/guide` and
`/docs-archive/old`, and never `/blog` or `/`. End `base_url` with `/` to confine the crawl to one
directory, and give the site root to crawl the whole host. A `base_url` naming a page
(`/docs/index.html`) reaches only URLs whose path begins with that page's. Redirects are followed
by the crawler itself, with the host, path and pattern rules re-applied at every hop, so a
redirect out of the base path fails that document rather than fetching it. `robots.txt` is the
one request outside the base path, read at the root of each origin. Hosts resolving to any
non-public address are refused whatever the allow-list says.

The walk starts at the `base_url` page and reaches every other page through links, so the path
patterns must admit that page. A registration or replacement whose patterns keep it out is a `400`
naming the pattern: `https://example.com/api/reference/` under the default exclusions, or
`included_path_patterns: ["/guide"]` over a base of `/docs/`. Give the crawl its own
`excluded_path_patterns`, or a base page the inclusions admit. A pattern still applies to every
page the walk reaches, so pages reached only through a page the patterns keep out are not crawled
either.

#### robots.txt

Unless `respect_robots_txt` is `false`, the crawl follows each site's `robots.txt` as
[RFC 9309](https://www.rfc-editor.org/rfc/rfc9309) describes it.

- **When it is read.** The file is read once per origin (scheme, host and port) per run, whether
  that run is the first crawl, a scheduled re-crawl or `POST /v1/reindex`, and it is kept for the
  rest of that run or for 24 hours, whichever ends first: a run still crawling an origin a day
  after reading its file reads it again, since RFC 9309 lets a crawler rely on one reading for no
  longer than that.
- **How it is fetched.** It goes through the same host allow-list, public-address check, timeout,
  pacing, `user_agent` and redirect handling as any page. The path filters do not apply to it.
- **Which rules apply.**
  - The rules come from the group that names the product token of `user_agent`. That is
    `ExcaliburDB` for the default `ExcaliburDB/1.0`, compared case-insensitively. When no group
    names it, the `*` group applies.
  - Within the group, the longest matching rule wins, and `Allow` wins a tie.
  - `*` and a trailing `$` work as the RFC defines them, and percent-encoded paths are compared
    after normalisation.
  - The first 512 KiB of the file are read.
- **Which URLs are checked.** Every URL is checked before it is requested: the base URL, each link
  the walk finds, and each redirect hop, conditional re-crawl requests included.
  - A disallowed URL is never listed or fetched.
  - A page redirected onto one is not fetched.
  - Both are counted in `entries_disallowed` on the source's status. They are not failures and
    not `entries_skipped`.
  - A page indexed before its site disallowed it is removed at the next re-crawl.
- **What each answer means.**

  | robots.txt answers | Meaning for that origin, for this run |
  |---|---|
  | `2xx` | Its rules apply |
  | any `4xx`, `404` included, or more than five redirects | Nothing is disallowed |
  | `5xx`, no answer, or a redirect off the allowed hosts | Everything is disallowed: the crawl fails, with `last_error` naming the origin and the reason |

  A crawl that meets an unreadable `robots.txt` fails rather than indexing what it could reach.
  A listing with that site's pages missing would otherwise be read as the site having deleted
  them. The indexed documents stay as they were, and the next re-crawl tries again.
- **`Crawl-delay` can only slow the crawl.** The gap before each request is the larger of this
  registration's pace and the site's `Crawl-delay`. The site's value is capped at 60 seconds.

The switch is per registration and there is no node-level one. The hosts a crawl may reach are
already the operator's choice, through `excalibur.ingest.allowed-hosts`, and ignoring one site's
robots.txt is a decision about that site. `GET /v1/ingest` shows it for a registration that set it.

#### Pages whose links cannot be read

The crawl finds pages by reading links, so a page it cannot read hides whatever only it links to.
A page that answers `5xx`, `408`, `429`, `401`, `403` or `407`, times out, or is larger than
`max_response_bytes` does not fail the crawl, and is not taken for a page with no links either: it
is a gap in the listing. The crawl goes on and lists what it can reach, and the run's `last_error`
says the listing was incomplete and names the first ten pages it could not read, with what each
answered (`"... 1 place(s) could not be read: https://docs.example.com/guide/ (links not read:
HTTP 503)"`). On a first crawl that is the only effect: the pages behind a gap are not indexed
until a crawl reads it. On a re-crawl it decides what is removed — see
[Re-index a source](#re-index-a-source) below. A page that answers `404`, `410` or any other
`4xx`, redirects somewhere the crawl does not follow, or is not HTML did answer, links to nothing,
and is no gap.

A crawl that reaches `max_documents` is a gap too, named after the base URL
(`"crawl budget of 10000 documents reached"`): the walk stopped with pages still to reach, and which
pages fit inside the budget can change from one run to the next. So a source larger than its budget
is never pruned by a re-crawl; raise the budget, or narrow the crawl with its path patterns, for
removals to be taken up again.

Settings that belong to the other source type are refused here with a `400` rather than accepted
and ignored, in both directions: `included_extensions`, `excluded_directories`,
`follow_symlinks`, `include_hidden`, `max_file_bytes` and `charset` on a crawl — whose
responses each name their own encoding in `Content-Type` — and `max_documents`,
`max_response_bytes`, `timeout_seconds`, `included_path_patterns`, `excluded_path_patterns`,
`user_agent`, `crawl_delay_ms` and `respect_robots_txt` on a filesystem walk. See [error responses](#error-responses). `max_depth` is the one
setting both understand.

**Response — `200 OK`**

```json
{
  "source_id": "docs-site",
  "source_type": "http",
  "status": "registered"
}
```

### Document size limits

A document is held whole while it is decoded, chunked and embedded, and is published only once
every chunk is written, so the node bounds a single document two ways, whichever way it arrives —
a crawled file, a fetched page, or one supplied to `POST /v1/documents`:

| Limit | Value | What happens past it |
|-------|-------|----------------------|
| Bytes | 104857600 (100 MiB); for a PDF, a quarter of the node's maximum heap, from 104857600 (100 MiB) to 1073741824 (1 GiB) | The document is not indexed |
| Chunks | 10000 | The document is not indexed |

At the default chunk size (512 tokens, 64 overlapping) the chunk limit is the one a text document
meets first, at roughly 18 MB. A document over the chunk limit, or an HTTP response over the byte
limit, or a file over a filesystem source's `max_file_bytes`, is counted in `documents_failed`
on the first crawl and on every re-crawl alike, and nothing of that version is searchable; on a
re-crawl the version indexed before it stays, as for any document a re-crawl fails on — a file
that grew past `max_file_bytes` is still there, and is not taken as deleted. A larger document has
to be split before it is ingested.

A PDF has the larger bound because most of its bytes are images and fonts, not text; the chunk
limit still governs what its text may cost. It is read whole, and its pages take up to half the
heap while it is converted, so the bound follows the heap: reading a 1 GiB PDF takes a 4 GiB heap
(`-Xmx4g`), and a larger PDF on a smaller heap fails, its message naming the heap, rather than
running the node out of memory. `max_file_bytes` and `max_response_bytes` cannot be set
past 1 GiB, since a larger file or body could only be read to be discarded. A filesystem crawl lists a file over its
`max_file_bytes` and does not read it: it counts as a failed document, not in `entries_skipped`,
and the reason, `File too large`, is in the node's log. An HTTP response over `max_response_bytes`
is stopped as soon as it passes the bound and counts as a failed document the same way. A registration recorded by an earlier version with a larger
value is restored at the limit, with a warning in the log, rather than refused.

### Error responses

All ingest errors use the common envelope `{"error": "<message>", "code": "<code>"}` with the appropriate HTTP status code; see [Error codes](#error-codes) for every code.

**`409 Conflict` — source already registered**

```json
{"error": "Source already registered: project-docs", "code": "source_exists"}
```

**`409 Conflict` — documents were supplied under that id**

```json
{"error": "Source 'notes' holds documents supplied directly; a crawl registered under its id would remove them on its first pass. Use a different source_id.", "code": "source_kind_conflict"}
```

A crawl decides for itself what its source holds, and its first pass removes every document under
that id it did not find — which is every document [supplied by hand](#supply-documents-directly).
A node only remembers the ids supplied during its current run, so after a restart it will accept a
crawl registered over documents it took earlier; keep the two kinds of source on separate ids
rather than relying on the refusal.

**`400 Bad Request` — missing or invalid field**

```json
{"error": "Bad Request: Field 'config.source_id' is required", "code": "invalid_request"}
```

**`400 Bad Request` — a filesystem filter sent to an HTTP crawl**

```json
{"error": "Bad Request: Field 'config.included_extensions' applies to a filesystem walk only: an HTTP crawl matches URLs, which have neither a file extension nor a directory, no symbolic links, and no local file to size. Remove it, or register this source with the source_type it belongs to.", "code": "invalid_request"}
```

Refused rather than dropped. The crawler has a URL and a host policy, not a directory tree, so
there is nothing for either filter to match. Accepting them would answer `200 registered` and then
crawl the whole site, with nothing in the response or in `/v1/ingest/status` to say the filter had
been discarded.

**`400 Bad Request` — a field no source takes**

```json
{"error": "Bad Request: Unknown field 'config.include_extensions': a filesystem source takes source_id, root_path, max_depth, included_extensions, excluded_directories, follow_symlinks, include_hidden, max_file_bytes, charset. Correct the name, or remove the field.", "code": "invalid_request"}
```

The same outcome for the same reason: a misspelled setting reads as absent, so the request would
be answered `200 registered` and the whole root walked. Every unknown field in `config` is named
in one answer, and a top-level member other than `source_type` and `config` is refused the same
way. `PUT /v1/ingest` applies the same rule, and so do the MCP `ingest_documents` and
`crawl_website` tools, which refuse an argument their schema does not declare before anything is
sent. A body that is not one well-formed JSON object is refused whole rather than read up to the
first member that cannot be parsed.

**`400 Bad Request` — a `root_path` that names a file**

```json
{"error": "Bad Request: Field 'config.root_path' must name a directory, not a file", "code": "invalid_request"}
```

Checked after the allow-list, so what kind of file a path is only answers for one the caller may
read, and the message names the field rather than echoing the resolved path. A value the node
cannot turn into a crawler for a reason of its own is answered `the source could not be built
from this configuration`, with the detail in the node's log, because that detail can describe
the node's filesystem.

**`400 Bad Request` — `source_id` longer than 256 characters**

```json
{"error": "Bad Request: 'config.source_id' must be at most 256 characters: 300", "code": "invalid_request"}
```

A source id is copied into every document's registry record and printed with every log line about
the source, so its length is multiplied by the size of the corpus rather than by the number of
requests. The routes that only look a source up — deregister, reindex, erasure and status — refuse
the same lengths, because nothing can be registered under one.

A source id may contain colons. A document's key is its source id, a colon and its document id,
and every chunk id begins with it, so a source whose id extends another's by a colon can produce a
key the other already holds: document `wiki:home.md` of source `team` and document `home.md` of
source `team:wiki` are both `team:wiki:home.md`. The first source to register a document under
the key keeps it. The other's document is refused before anything of it is written, on every crawl
and re-crawl and from `POST /v1/documents`, counted in `documents_failed`, and named as refused
because another source holds its key — in the source's `/v1/ingest/status` error after a crawl,
in `last_error` on `/v1/reindex/status` after a re-crawl. It is a failure retrying does not cure,
so give one of the sources an id that does not collide. An erasure, a
re-crawl or a document listing under the other source never reaches the holder's document.

**`400 Bad Request` — an `X-Excalibur-Namespace` that is not a legal namespace id.** Refused
before the body is read, rather than registered into `shared`: a source filed under a tenant the
caller did not name has crossed a tenancy boundary with nothing downstream to show it.

**`403 Forbidden` — the target is not allow-listed.** A `root_path` outside
`excalibur.ingest.allowed-roots`, or a `base_url` whose host is not in
`excalibur.ingest.allowed-hosts` or resolves to an address that is not public — loopback,
private, link-local, carrier-grade NAT (`100.64.0.0/10`), benchmarking, documentation, reserved,
multicast or IPv6 unique-local, or an IPv6 form (IPv4-mapped, NAT64, 6to4) carrying such an IPv4
address. Both lists are empty by default, and empty means disabled.

**`413 Payload Too Large`** — the body is over 1 MB.

**`429 Too Many Requests`** — the node already holds `excalibur.ingest.max-sources` registrations
(256 by default). Not the rate limiter's `429`, and it carries no `Retry-After`: it clears when a
source is deregistered, not when time passes.

**`405 Method Not Allowed` — a method other than GET, POST, PUT or DELETE**

```json
{"error": "Method Not Allowed - Use GET to read the registrations, POST to register a source, PUT to replace its configuration or DELETE to stop crawling it", "code": "method_not_allowed"}
```

Unauthenticated, and charged against the read budget: which handler serves a request is decided
before its token is, so an uncharged 405 would be free to send.

### Read the registrations back

What every source was registered as, so the crawl a node is running can be checked against the
one that was intended — after a restart restored them from the catalog, or on a node nobody
present configured.

**Request — all sources**

```bash
curl http://localhost:8080/v1/ingest
```

**Response — `200 OK`**

```json
{
  "sources": [
    {
      "source_id": "project-docs",
      "source_type": "filesystem",
      "registered": true,
      "namespace": "shared",
      "config": {"included_extensions": "md,txt", "max_depth": "10", "root_path": "/data/docs"}
    },
    {
      "source_id": "docs-site",
      "source_type": "http",
      "registered": true,
      "namespace": "acme",
      "config": {"base_url": "https://docs.example.com", "crawl_delay_ms": "500", "max_documents": "500"}
    }
  ]
}
```

**Request — specific source**

```bash
curl "http://localhost:8080/v1/ingest?source_id=project-docs"
```

Answers the bare object rather than the array, and `404` for an id nothing is registered under.

`namespace` is the graph namespace this source's facts are staged into, fixed when it was
registered by the `X-Excalibur-Namespace` header on `POST /v1/ingest`. It is always present: a
registration that named none reads `shared`, so a single-tenant node looks the same as a
multi-tenant one and a missing field never has to be interpreted.

`registered: false` means the catalog holds the registration but the node is not crawling it —
a source whose target stopped being allow-listed, which the startup log names. Its documents
are still queryable; it is not being re-crawled.

`config` is an allow-list of the settings a source is built from, not an echo of the stored
record. The keys it returns are `root_path`, `included_extensions`, `excluded_directories`,
`max_depth`, `follow_symlinks`, `include_hidden`, `max_file_bytes`, `charset`, `base_url`,
`max_documents`,
`max_response_bytes`, `timeout_seconds`, `included_path_patterns`, `excluded_path_patterns`,
`user_agent`, `crawl_delay_ms` and `respect_robots_txt` — each only when the registration stored
it; an HTTP source with no `respect_robots_txt` obeys robots.txt. Any other key is listed by name under `withheld` and its value is not returned. Nothing
in a source's configuration is secret today, but a read-back that echoes whatever it finds
becomes a way out for the first setting that is — a header, a cookie, a signed URL — and that
change would be made in the registration code, not here.

### Replace a source's configuration

Changes what a registered source crawls — a narrower root, a new filter, a gentler crawl delay —
without deregistering it. The body is the one `POST /v1/ingest` takes, validated the same way:
the same required fields, the same bounds, the same allow-lists.

```bash
curl -X PUT http://localhost:8080/v1/ingest \
  -H "Content-Type: application/json" \
  -d '{"source_type": "filesystem", "config": {"source_id": "project-docs",
       "root_path": "/data/docs/handbook", "included_extensions": [".md"]}}'
```

**Response — `200 OK`**

```json
{"source_id": "project-docs", "source_type": "filesystem", "status": "updated"}
```

The source keeps its id, its namespace, its `/v1/ingest/status` history, its place in the
re-crawl schedule and every document it already indexed. The new configuration is recorded in the
source catalog before the running source is swapped, so `GET /v1/ingest` and every later restart
show it; a catalog that cannot be written leaves the old configuration in force. No crawl is
started: the next scheduled re-crawl uses the new configuration, or `POST /v1/reindex` runs one
now. The whole configuration is replaced, not merged — a setting left out of the body goes back
to its default. `source_type` may change too; the next crawl then removes whatever the old
configuration indexed that the new one does not find.

A setting that changes how a file's bytes become text — `charset` — reaches the documents already
indexed as well. Each document's registry entry records how its text was read out of its bytes
(the encoding, and whether it was HTML reduced to its text), and the next re-crawl reads a document
again when its bytes are unchanged but would now be read differently, so a directory indexed as
mojibake is re-read in the encoding it was corrected to. A setting that does not change the text —
a crawl delay, a filter, a timeout — reads nothing again. A document indexed before the node
recorded this is taken to have been read as its source reads it now; its entry gains the record at
the first re-crawl, and a `charset` changed after that is seen.

**Error — `404 Not Found`** (`source_not_found`) — no source is running under that id. A catalog
record the node could not start at boot (`registered: false` on `GET /v1/ingest`) is not running either; register it
again with `POST`.

**Error — `409 Conflict`** (`source_busy`) — a crawl or re-index of the source is running, and would carry on with
the configuration it started with; send the replacement again once it has finished, or stop it —
a crawl with `DELETE /v1/ingest/run`, a re-index with `DELETE /v1/reindex`. Also `409`
(`source_namespace_mismatch`) when `X-Excalibur-Namespace` names a namespace other than the one the
source was registered in: its documents' facts are already staged there, and moving a
source is a deregistration and a new registration.

**Error — `400 Bad Request`**, **`403 Forbidden`**, **`413 Payload Too Large`** — as for
`POST /v1/ingest`. **`503 Service Unavailable`** — the catalog could not be written, or the node is
shutting down; nothing was changed.

### Check progress

**Request — all sources**

```bash
curl http://localhost:8080/v1/ingest/status
```

**Response — `200 OK`** (wrapped in `sources` array)

```json
{
  "sources": [
    {
      "source_id": "project-docs",
      "state": "crawling",
      "progress": 0.7300,
      "entries_ingested": 450000,
      "entries_pending": 170000,
      "entries_skipped": 1204,
      "entries_disallowed": 0,
      "documents_failed": 0,
      "last_updated_ms": 1730000042000,
      "last_error": null
    },
    {
      "source_id": "docs-site",
      "state": "idle",
      "progress": 1.0000,
      "entries_ingested": 12034,
      "entries_pending": 0,
      "entries_skipped": 0,
      "entries_disallowed": 37,
      "documents_failed": 0,
      "last_updated_ms": 1729900000000,
      "last_error": null
    }
  ]
}
```

**Request — specific source**

```bash
curl "http://localhost:8080/v1/ingest/status?source_id=project-docs"
```

**Response — `200 OK`** (bare status object, not wrapped)

```json
{
  "source_id": "project-docs",
  "state": "crawling",
  "progress": 0.7300,
  "entries_ingested": 450000,
  "entries_pending": 170000,
  "entries_skipped": 1204,
  "entries_disallowed": 0,
  "documents_failed": 0,
  "last_updated_ms": 1730000042000,
  "last_error": null
}
```

`last_updated_ms` is when this source last did anything — finished a crawl, failed one, reported
progress. Without it an `idle` source reads the same whether it was crawled a minute ago or
before a restart three weeks back, and "is the index still following the source?" cannot be
answered from the API at all.

The whole response survives a restart. The node writes each source's last finished run to
`<data dir>/source-status`, and a source it brings back reports that run — the same counts, error
and `last_updated_ms` — until its next run replaces it. A run the restart cut short is not
reported as still running: it comes back `idle`, with `last_error` reading `The run in progress
when the node stopped did not finish`. A `source-status` the node cannot read is logged and
ignored rather than failing the start; each source then reports from its next run.

`entries_skipped` is how many of the files the crawl listed were not text and so had nothing in
them to index — images, archives, compiled output, anything whose decoded bytes carry a U+0000 or
run a third or more replacement characters. It is reported apart from `last_error` on purpose: a
crawl root holding those beside its documents is ordinary, not broken. A source that indexed far
fewer documents than the directory holds, with `last_error` null, is answered by this number.
Narrow `included_extensions` if you want those files never read in the first place.

An HTML or XHTML document — a response served as `text/html` or `application/xhtml+xml`, or a
`.html`, `.htm` or `.xhtml` file — is indexed by the text it shows: tags and comments are removed,
`script` and `style` contents dropped, character references decoded, and block boundaries kept as
line breaks so neighbouring words do not run together. Every other type is indexed as it reads.

Every run rewrites it, including a re-crawl — the scheduled one and `POST /v1/reindex` alike — so
it describes what the root holds now and not what it held the first time the node walked it. A
run that lists no documents at all sets it back to zero too. A re-crawl that is cancelled or fails
once it has begun on its documents writes what it had passed over by then; one that ends while
still listing the source leaves the figure as it was.
Every run also counts the same thing: an empty file, or one that decodes to nothing the chunker
can index, is passed over without being counted, on the first crawl and on every re-crawl, so an
unchanged root reads the same number after either. The
other counts on this response belong to the run that wrote them; a reindex reports its own
progress through `GET /v1/reindex/status`.

`entries_disallowed` is how many pages a web crawl left alone because the site's `robots.txt`
disallows them: the links it met and did not follow, and the pages whose redirect led onto a
disallowed URL. It is a separate count, not part of `entries_skipped`, because the two mean
different things. A skipped file is not text. A disallowed page is one the site asked to be left
out, and only the site's owner, or a registration with `respect_robots_txt: false`, can change
that. It is not an error and is not in `last_error`.

Like `entries_skipped`, it is rewritten by every run, re-crawls included — a cancelled or failed
one as far as it got — and it is always 0 for a filesystem source. A `robots.txt` the site cannot serve is a different case, reported through
`last_error`: see [robots.txt](#robotstxt).

`documents_failed` is how many documents the crawl listed and could not index: a read or fetch
that failed, a document over the per-document limits, or one whose chunks could not all be
embedded and written. Unlike the two counts above it is a failure, the same one `last_error`
states in words, and those documents are not searchable. It is the count `POST /v1/documents`
answers with under the same name. It belongs to the ingestion run that wrote it; a reindex counts
its own failures on `GET /v1/reindex/status`.

A crawl that could not read every page for links finishes `idle` with `last_error` set even when
`documents_failed` is 0, saying the listing is incomplete and naming the pages; see
[Pages whose links cannot be read](#pages-whose-links-cannot-be-read).

**Response — `404 Not Found`** (unknown source)

```json
{"error": "Source not found: project-docs", "code": "source_not_found"}
```

`state` is one of `idle`, `crawling`, `embedding`, `indexing`, or `unconfigured`. `progress` is
`[0.0, 1.0]`. `last_error` describes the most recent ingestion run, and is cleared when the next
one starts. It is `null` for a run that ingested every document it listed, and set when the run:

- failed outright — the crawl or the ingestion broke, and the message says how;
- finished but left documents behind — `N of M documents were not ingested; each failure is
  logged separately`, with the source still `idle` and what did land searchable;
- was stopped before it finished, as a shutdown stops it — `Ingestion stopped`;
- was cut short by a restart — `The run in progress when the node stopped did not finish`, as
  above;
- could not run because the node is `unconfigured`, below — or, on such a node, could not even
  read the source to count what it holds.

A reindex of the source reports on `GET /v1/reindex/status` instead and leaves this field alone.

`unconfigured` means this node's ingestion pipeline failed to wire at startup. The source was still
crawled, so the documents that exist are counted into `entries_pending` and none were indexed, and
`last_error` says where the reason is — the startup log, under `Failed to configure ingestion
pipeline`. It is deliberately not reported as `idle` at `progress: 1.0`, which would make a node
that indexes nothing at all look exactly like a successful run. A node with no model in use is not
this state: that node has a pipeline and indexes lexically.

### Supply documents directly

`POST /v1/ingest` registers a target for the node to crawl, and a crawl target has to be
allow-listed — a filesystem root or a host the operator named. That is the right policy for a node
that goes and reads things by itself, and it leaves no way in for a client that already holds the
documents and has nowhere the node is permitted to read them from. `POST /v1/documents` is the
other direction: the caller brings the content.

```bash
curl -X POST http://localhost:8080/v1/documents \
  -H "Authorization: Bearer $EXCALIBUR_API_AUTH_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{
    "source_id": "notes",
    "documents": [
      {"document_id": "meeting-2024-03.md", "text": "Notes from the March review ..."},
      {"document_id": "handbook.md", "text": "Onboarding handbook ...", "content_type": "text/plain"}
    ]
  }'
```

```json
{"source_id": "notes", "documents_ingested": 2, "chunks_ingested": 9,
 "documents_failed": 0, "stopped": false}
```

The documents are chunked, embedded and indexed inside this request, so a `200` means they are
searchable — not that indexing was scheduled. That is the difference from `POST /v1/ingest`, which
answers as soon as the source is registered and leaves the crawl to run behind the response,
because a crawl is of unknown size and duration.

On a node with `excalibur.graph.extraction-enabled=true` and a chat endpoint in use (without one,
extraction is inactive and `/v1/graph/build` reports `"extraction": "missing_api_key"`, or
`"chat_disabled"` when `excalibur.llm.chat-enabled=false`), the facts
extracted from supplied
documents are staged into the `shared` namespace's graph, ready for the next
`POST /v1/graph/build` there. That is fixed rather than chosen per request: this route refuses the
`X-Excalibur-Namespace` header like every other corpus route, and a supplied source leaves no
registration to record a namespace in. `POST /v1/erasure` withdraws them from the same place.

| Field | Type | Required | Meaning |
|-------|------|----------|---------|
| `source_id` | string | yes | What the documents are recorded as belonging to, so `/v1/erasure` can name them later. It is not a crawl registration: there is nothing behind it for `/v1/reindex` to re-read, which answers `404` for it. At most 256 characters |
| `documents` | array | yes | 1 to 256 documents |
| `documents[].document_id` | string | yes | Names the document within its source. Posting the same id again replaces what the node holds under it; see below. At most 512 characters |
| `documents[].text` | string | yes | The document's text. Empty is refused rather than indexed, because it would produce no chunks and be reported as ingested while being unfindable. Text that is not text — one carrying U+0000, which a crawl treats as the mark of a binary file — is refused for the same reason |
| `documents[].content_type` | string | no | Defaults to `text/plain`. `text/html` or `application/xhtml+xml` indexes the text the markup shows rather than the markup — tags, scripts and styles stripped, character references decoded — the same as for a crawled page |
| `documents[].last_modified_millis` | int | no | Epoch millis; `0` when unknown |

Re-posting a `document_id` is how a supplied document is updated. The new version is written and
published first; only then is whatever the previous version held past the new one's last chunk
removed from storage and from the lexical index, so a query sees one version or the other and never
neither, and a later `/v1/erasure` of the document removes all of it. A replacement that fails is
counted in `documents_failed` and the previous version stays registered and searchable: one that
could not be embedded wrote nothing, and one that failed while being written has what it wrote
past the previous version removed — the chunk positions the two share may already hold the new
text, so post the document again to finish the replacement. The same holds for the first crawl of
a source registered again after `DELETE /v1/ingest`, whose documents the node kept.

The previous version's vectors go with it. Every graph node is attributed to the chunk it embeds,
so a chunk position the new version rewrites is answered from its new vector alone once the node's
integration worker reaches the write, and a position past the new version's end loses its vector
before its chunk is tombstoned. Until the worker reaches a rewrite, the write log answers for that
chunk — and only with its latest version.

Graph facts go with it too. Every fact and snippet staged from a document carries the same source
id whatever version it came from, so a replacement withdraws everything staged from the document —
exactly as `/v1/erasure` does, labels excepted — before it stages what the new version says. The
graph being served keeps what it was built from until the next build, which no longer holds the
earlier version's facts. Nobody has to ask for it: the node rebuilds a namespace whose graph is
behind its staging by itself, once staging has been quiet for
`excalibur.graph.auto-build-debounce-seconds` (see [Keeping the graph current](README.md#keeping-the-graph-current));
`POST /v1/graph/build` publishes it at once. A withdrawal rewrites the namespace's staging logs, so
it is paid per replaced or removed document that had facts staged; one that fails is logged, counted in
`graph.ingest.withdrawalFailures` on `/v1/stats` and retried until it is made, and the new
version's facts are not staged, since the retry withdraws by document and would take them with the
old ones. Two
versions of one document published in quick succession are reported to the graph in the order
they were published, and a version already superseded when its turn comes is skipped.

**Error — `400 Bad Request`** — no `source_id`, no `documents`, more than 256 of them, a document
with no `document_id`, a `document_id` over 512 characters, no `text` or text that is not text,
the same `document_id` twice in one request, or a member the request or a document does not take
(named in the error, as `documents[0].contentType`: read as absent, it would index an HTML page as
plain text).

**Error — `409 Conflict`** — either the `source_id` is a registered crawl source
(`source_kind_conflict`), or a run over that source is already in flight (`conflict`). The first
is refused because documents recorded under a crawl's id are removed the next time that crawl is
reindexed — the crawl does not list them, and reindexing removes what a source has stopped
listing. Use a `source_id` of your own.

**Error — `413 Payload Too Large`** — the body is over 1 MB. Split the batch.

**Error — `503 Service Unavailable`** — `shutting_down`: the node is stopping and ingests nothing
more. Send the batch to another node, or resend once this one is back.

**Error — `405 Method Not Allowed`** — a method other than `GET` or `POST` on `/v1/documents`.
Unauthenticated and charged against the read budget, for the same reason as the other two-method
routes above. The `503` for a node with no ingestion pipeline is *not* unauthenticated: it
describes the deployment, so it is answered only to a caller that has already authenticated.

**Error — `429 Too Many Requests`** — this node already holds supplied documents under as many
`source_id`s as `excalibur.ingest.max-sources` allows (256 by default). Adding to a `source_id` it
already holds is never refused for this reason; only a new one is. The bound is the same one the
crawl registry uses, because an id holding supplied documents is an id no crawl can be registered
under.

**Error — `500 Internal Server Error`** — the run itself failed, for example an embedding endpoint
that refused. Reported rather than answered `200` with zero counts: a run that failed and a run
that ingested nothing are different outcomes.

**Error — `503 Service Unavailable`** — the node was started without an ingestion pipeline.

The `409` for a registered crawl source is checked twice, before and after the id is recorded, so
a crawl registered while the request was being handled is caught rather than raced past. The crawl
wins that race and the supplied batch is refused, because the crawl is what would delete the
documents.

The refusal runs the other way too: `POST /v1/ingest` answers `409` for a `source_id` that
documents have been supplied under, because a crawl decides for itself what its source holds and
its first pass removes every document under that id it did not find. A node only remembers the
supplied ids from its current run, so after a restart it will accept a crawl registered over
documents it took earlier — the loss is the same either way, so keep the two kinds of source on
separate ids.

### Re-index a source

Re-crawl a source now and index what changed, without taking it out of service. Each document's
previous version stays queryable until its replacement has been published, and a document's chunks
are published together, so a query sees one version or the other and never half of each. A node with
a segment catalog first asks the storage engine for a separate segment to rebuild the source into;
the engine never offers one — a segment the catalog creates is not one the engine writes to — so the
run rebuilds in place, and no segment is retired.

**Request**

```bash
curl -X POST http://localhost:8080/v1/reindex \
  -H "Content-Type: application/json" \
  -d '{"source_id": "project-docs"}'
```

**Response — `202 Accepted`**

```json
{
  "source_id": "project-docs",
  "status": "reindexing",
  "message": "Reindex started in background"
}
```

**Error — `404 Not Found`** — no crawl is registered under that id. That includes a `source_id`
used only with `POST /v1/documents`: supplied documents have no target to re-read, and are updated
by posting them again.

A reindex keeps the vector index, the lexical index and the graph in step with what it rewrites,
the way a replacement does. A document it finds new has its facts extracted and staged; one it
finds changed has everything staged from its earlier version withdrawn and the new version's facts
staged in its place; and one its source no longer lists has everything staged from it withdrawn.
All three go to the namespace the source was registered in, through the same reporting a crawl and
`POST /v1/documents` use, so a re-crawl and a re-post of one document reach the graph in the order
they were published. A node with no chat model extracts nothing, and a removal still withdraws.
The graph being served changes at the next build — the node's automatic one, or
`POST /v1/graph/build`.

Queries running during a reindex see each document it rewrites as one version: the previous one
until the rewrite begins, none while the new version's chunks are written over it, and the new one
once it is published whole. A document whose rewrite fails after overwriting part of it stays out of
results until a later reindex publishes it whole, including across a restart.

A document is removed under the same per-document lock a publication or an erasure takes, and only
if its registry entry is still the one the reindex read when it listed the source. One posted again
or erased while the reindex ran is left alone — the later write stands — and the next reindex reads
it afresh.

```json
{"error": "Source not found: unknown-source. Only a source registered with POST /v1/ingest can be reindexed; documents supplied with POST /v1/documents are replaced by posting them again", "code": "source_not_found"}
```

**Error — `409 Conflict` (reindex already running for that source)**

```json
{"error": "Reindex already in progress for source: project-docs", "code": "reindex_in_progress"}
```

**Error — `405 Method Not Allowed` — a method other than POST or DELETE**

```json
{"error": "Method Not Allowed - Use POST to start a reindex or DELETE to stop one", "code": "method_not_allowed"}
```

**Error — `400 Bad Request`** — the body is not JSON, or `source_id` is missing, not a string, or
not a legal source id. **`413 Payload Too Large`** — the body is over the request size limit.
**`500 Internal Server Error`** — an unexpected failure starting the run; the reason is in
the node's log.

**Error — `503 Service Unavailable`** — the node was started without a reindexer, so there is
nothing behind the route. Reported rather than accepted: answering `202` would leave the source
marked "reindexing" for the life of the process while nothing ran, and block every later request
for it.

Unauthenticated, and charged against the read budget, like the other routes that answer two
methods: which handler serves a request is decided before its token is, so an uncharged 405 would
be free to send. It names only the verbs this route takes, which the route table already gives.

A node without an embedding endpoint reindexes too. It re-reads the source, re-chunks it and
rewrites the lexical index, and skips only the embedding step — the same half it skipped when
the source was first ingested, so the reindexed corpus is exactly what an ingestion on that node
would have produced. `state` goes to `indexing` rather than `embedding` while it runs, and the
startup log says which under `Reindexing will re-chunk and re-index without embedding`.

The scheduled re-crawl on `excalibur.ingest.reindex-interval-ms` follows the same path, so a
lexical-only node does pick up later edits to its sources.

Either way, only what changed is rewritten. An HTTP source is asked about each page it already
holds with a conditional GET — the `ETag` and `Last-Modified` it reported last time, sent back as
`If-None-Match` and `If-Modified-Since` — and a `304 Not Modified` leaves that page as it is
without its body being transferred. Any other answer is compared by content hash, and a page that
changed is fetched and replaced. The two validators are kept in `<data dir>/document-registry`, so
the first re-crawl after a restart asks the same questions rather than transferring the whole site.
A filesystem source reads each file and compares its length and content hash. A file touched,
copied or restored with its bytes intact is not rewritten, whatever its modification time says;
the new time is recorded in the registry instead.

A document the re-crawl cannot ask about is neither changed nor current: the request timed out,
the server answered `5xx`, `408`, `429`, `401` or `407`, or it answered `304` to a request that carried no
validators, which names no version at all. Its indexed version stays, it is counted in `documents_failed` and
`documents_unchecked` on the reindex status below, with the first ten named in
`unchecked_sample`, and the next re-crawl asks again. The reason for each is in the node's log.

A page the re-crawl drops is removed because it is no longer listed, so a removal is only made
over a listing that saw the whole source. When the crawl could not read a page for links
([above](#pages-whose-links-cannot-be-read)), every indexed page it did not list is kept as it is,
counted in `documents_kept_unlisted` on the reindex status below, and the gaps are named in
`last_error`; the next re-crawl whose listing is complete removes what has really gone. A `503`
from a hub page therefore removes nothing below it, and a `503` from the base URL — which is itself
a listed page — does not empty the source. A page that answered `404` or `410`, or that the site's
`robots.txt` now disallows, is still removed, because the site answered for that page. A filesystem
re-crawl keeps a file the same way when it cannot read its attributes or real location, such as a
link into a directory the node may not search.

### Re-index status

`POST /v1/reindex` answers 202 and works in the background, so this is how the run's verdict
gets back to the caller. Same shape as `/v1/ingest/status`, with one source or all of them.

**One source**

```bash
curl "http://localhost:8080/v1/reindex/status?source_id=project-docs"
```

```json
{
  "source_id": "project-docs",
  "state": "indexing",
  "cancelled": false,
  "progress": 0.6200,
  "documents_processed": 62,
  "documents_total": 100,
  "documents_failed": 1,
  "documents_unchecked": 1,
  "unchecked_sample": ["https://docs.example.com/guide/install"],
  "documents_kept_unlisted": 0,
  "started_at_ms": 1730000000000,
  "finished_at_ms": 0,
  "last_error": null
}
```

**All sources**

```bash
curl http://localhost:8080/v1/reindex/status
```

```json
{"sources": [{"source_id": "project-docs", "state": "idle", "cancelled": false, "progress": 1.0000, "documents_processed": 100, "documents_total": 100, "documents_failed": 0, "documents_unchecked": 0, "unchecked_sample": [], "documents_kept_unlisted": 0, "started_at_ms": 1730000000000, "finished_at_ms": 1730000042000, "last_error": null}]}
```

`state` is one of `crawling`, `embedding`, `indexing` while a run is in flight, `idle` at
`progress: 1.0` once it finished, `cancelled` when someone stopped it, or `failed` with
`last_error` set when it stopped without finishing: it failed on documents and neither indexed
any nor confirmed any current, or it could not run at all — the source could no longer be found
(`"Source not found: ..."`), no volume had room for the rolling replacement (`"No volume available
for reindex"`), the run raised an exception (`"Reindex failed (<type>); see the node's log ..."`),
or it could not be started (`"Reindex could not be started"`). A document the source confirmed
unchanged counts as work done, so a
re-crawl of a source that has barely moved, with one page timing out, has not failed. A run that
indexed or confirmed some documents and failed on others finished, so it reads `idle`, with `last_error` counting what failed and what
was indexed (`"Reindex completed with 3 errors; 400 documents indexed; see the node's log for the
reason"`); a clean run is `idle` with `last_error: null`. A run whose listing had gaps is not
clean even when nothing failed: `last_error` says so and names them (`"Reindex completed; 400
documents indexed; the listing was incomplete, so 12 documents it did not list were kept rather
than removed: 1 place(s) could not be read: https://docs.example.com/guide/ (links not read: HTTP
503)"`). `cancelled` and `failed` are different answers and the
`cancelled` boolean says which without parsing `state`: a stopped run is the outcome you asked
for, and reporting it as a crash sends an operator looking for a fault that is not there.
`finished_at_ms` is when the run ended — `0` while one is still going — so how long it took, and
how stale its result is, are both readable without watching it.
`last_error` names the shape of the failure and how many documents it affected, and points at
the node's log for the reason itself — the reasons come from storage, the lexical index and the
embedding client, and carry filesystem paths and endpoint URLs that a read token should not be
enough to see. A source that has never been reindexed is a `404`, not an invented idle run — "nothing has been
asked of it" and "it ran and did nothing" are different answers, and only the second means the
corpus was rewritten. Deregistering a source with `DELETE /v1/ingest` clears its entry here.

`documents_`, not `entries_`: a reindex counts documents, where the ingest status's `entries_`
counts chunks. Both counters are the run's own — `documents_total` is the number of documents
the change detection found to be new or changed, and `documents_processed` goes up by one as
each of them is written. `progress` is their ratio and nothing else.

`documents_failed` is how many documents the run could not index or could not check: a fetch or
read that failed, a document over the per-document limits, one whose chunks could not all be
embedded and written, and the unchecked ones. It rises as the run goes, so a cancelled or failed
run says what it had failed on by then, and each of those documents keeps the version indexed
before. `documents_unchecked` is the part of it whose source could not be asked whether they had
changed, and `unchecked_sample` names the first ten by document id — the id a query result carries,
not an error message. The count is always whole.

`documents_kept_unlisted` is how many indexed documents the re-crawl did not list and kept rather
than removed, because its listing had gaps — pages it could not read for links, named in
`last_error` with a status or a kind of failure, never an error message. They are not in
`documents_failed`: nothing was asked of them, and each keeps the version indexed before. It is 0
whenever the listing was complete.

**Error — `404 Not Found`**

```json
{"error": "No reindex has been run for source: project-docs", "code": "not_found"}
```

**Error — `400 Bad Request`** — the `source_id` parameter is not a legal source id.

### Stop a re-index

A rolling replacement holds its source's claim until it ends, and every other re-index of that
source is answered `409` while it does. One that hangs — a source whose fetch never returns — holds
it for the life of the process, and without this the only way out is restarting the node.

```bash
curl -X DELETE http://localhost:8080/v1/reindex \
  -H "Authorization: Bearer $EXCALIBUR_API_AUTH_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"source_id": "project-docs"}'
```

```json
{"source_id": "project-docs", "cancelled": true,
 "message": "Reindex was asked to stop; poll /v1/reindex/status for when it has"}
```

`"cancelled": false` means no re-index of that source was running — an answer rather than an error,
since the state you were asking for is the state you now have.

The run is *asked* to stop; it stops at its next checkpoint and releases its claim then. **The
checkpoint is a document boundary**, so the longest it can keep going is the one document already
under way — by design, not by omission: a document's chunks are published together or not at all,
and a stop that landed mid-document would leave chunks in storage that no registry entry names.
A document interrupted partway through is abandoned whole and left on its previous version. The
claim is deliberately not dropped here: handing the source to a second re-index while the first is
still winding down is the data loss the claim exists to prevent, because both compare against the
same registry entries and each retires the version it replaced — which can be the one the other has
just published. `GET /v1/reindex/status` is what
says when it has actually ended.

**Error — `404 Not Found`** — no source is registered under that id. **`400`** and **`413`** as for
starting one.

### Stop an ingestion run

Stops the run in flight and leaves the source registered. This is what you want for a crawl that
is hammering a site: `DELETE /v1/ingest` stops it too, but also deregisters the source, and
getting it back means re-sending the whole registration. Here the source stays, and is crawled
again at its next scheduled interval.

**Request**

```bash
curl -X DELETE http://localhost:8080/v1/ingest/run \
  -H "Content-Type: application/json" \
  -d '{"source_id": "docs-site"}'
```

**Response — `200 OK`**

```json
{
  "source_id": "docs-site",
  "stopped": true,
  "still_registered": true,
  "detail": "Ingestion was asked to stop; poll /v1/ingest/status for when it has. The source stays registered and is crawled again at its next scheduled interval."
}
```

`"stopped": false` means nothing was running for that source — an answer, not an error, since the
state you asked for is the state you have. The run is *asked* to stop and stops at its next
checkpoint, so `/v1/ingest/status` is what says when it has.

**Error — `404 Not Found`** — no source is registered under that id.

**Error — `400 Bad Request`** — the body is not JSON, or `source_id` is missing, not a string, or
not a legal source id. **`413 Payload Too Large`** — the body is over the request size limit.
**`405 Method Not Allowed`** — any method but `DELETE`.

### Stop crawling a source

Takes a source out of the crawl: any ingestion run and any re-crawl in flight are stopped and
waited for (up to thirty seconds for the two together — a run finishes the document it is on), its
`/v1/ingest/status` and `/v1/reindex/status` entries are cleared, and it is removed from the
re-crawl schedule. **The documents it already indexed
are kept** and stay queryable — this is the routine case of a source that moved, went stale or
finished, and it is deliberately not the same route as erasing them.

**Request**

```bash
curl -X DELETE http://localhost:8080/v1/ingest \
  -H "Content-Type: application/json" \
  -d '{"source_id": "project-docs"}'
```

**Response — `200 OK`**

```json
{
  "source_id": "project-docs",
  "deregistered": true,
  "runs_stopped": true,
  "documents_kept": true,
  "detail": "Crawling stopped. Documents already indexed are unchanged and still queryable; POST /v1/erasure removes them."
}
```

`runs_stopped` is `false` when a run was still finishing a document when the wait ran out. The
source is deregistered all the same and is not crawled again, but that run may still write the
document it is on; `detail` says so.

**Error — `404 Not Found`** — no source is registered under that id. Reported rather than answered
with a quiet success, so a misspelled id does not read as a stopped crawl.

**Error — `400 Bad Request`** — the body is not JSON, or `source_id` is missing, not a string, or
not a legal source id. **`413 Payload Too Large`** — the body is over the request size limit.
**`503 Service Unavailable`** — the deregistration could not be recorded in the source catalog;
the source is still registered and still crawled, and the request can be retried.

### Erase a document

Removes named documents from the corpus: their chunks leave storage, they are erased from the
lexical index, and their registry entries are dropped. Use this for content someone asked to have
removed. For content that merely changed, reindex the source instead — a reindex removes what the
source stopped listing, and it does not touch a document the source still has.

**Request**

```bash
curl -X POST http://localhost:8080/v1/erasure \
  -H "Content-Type: application/json" \
  -d '{"source_id": "project-docs", "document_id": "handbook.md"}'
```

`document_ids` takes an array instead, up to 1000 per request. Add `"compact": true` to rewrite the
lexical index before the reply, so the chunks are off disk rather than scheduled for removal — it
costs a rewrite of every segment holding a tombstone, which is why it is not the default.

To erase everything one source contributed, without listing its documents:

```bash
curl -X POST http://localhost:8080/v1/erasure \
  -H "Content-Type: application/json" \
  -d '{"source_id": "project-docs", "scope": "source"}'
```

`scope` is a separate word rather than an omission: a request naming no document is a `400`, so
"everything" cannot be reached by a client that forgot a field. It cannot be combined with
`document_id` or `document_ids` either. A source-scoped erasure first **deregisters the source**
— stopping any ingestion run and any re-crawl in flight and waiting for them to end, clearing its
status entries and cancelling its re-crawl schedule — so nothing restores what was just erased,
and reports `source_deregistered`. A run of documents supplied under the id with
`POST /v1/documents` is stopped and waited for too. Each request erases up to 1000 documents and
reports `documents_remaining`; repeat until it reaches zero. The runs are waited for before
anything is erased, up to thirty seconds for all of them together, because a run finishes the
document it is on and would otherwise register it after the erasure had looked.

**Response — `200 OK`, or `202 Accepted` while the graph half is still queued**

```json
{
  "request_id": "0b7e1f7a-3c1d-4e59-9a4f-2a6f1d0c9e11",
  "source_id": "project-docs",
  "scope": "document",
  "documents_erased": 1,
  "documents_incomplete": 0,
  "documents_not_found": 0,
  "documents_remaining": 0,
  "source_deregistered": false,
  "chunks_erased": 7,
  "chunks_unindexed": 7,
  "chunks_not_removed": 0,
  "chunks_still_searchable": 0,
  "vectors_hidden": 7,
  "compacted": false,
  "chunks_reclaimed": 0,
  "outstanding": 7,
  "graph_requests_submitted": 1,
  "graph_requests_satisfied": 1,
  "graph_requests_withheld": 0,
  "graph_outstanding": 0,
  "graph_compacted": true,
  "graph_erasure_complete": true,
  "graph_detail": "compacted: 4 edge(s) removed for 1 request(s)",
  "detail": "not due: 7 of 41230 chunk(s) tombstoned across 3 segment(s)"
}
```

The removals are counted separately because either can fall short:

- `chunks_erased` left storage, which is the only place a chunk's text and vector live.
- `chunks_unindexed` were erased from the lexical index, which stops them matching immediately.
- `vectors_hidden` counts the HNSW nodes this request retired across every segment's vector graph — the vectors of the documents' chunks, including those of versions the documents replaced — so no vector query ranks them again. A node already retired, by an earlier erasure or by the node replaying the chunk's deletion, is not counted again, so a repeated request reports `0`. The nodes' disk space is reclaimed when their graph is compacted.
- `compacted` is true only when nothing is owed afterwards: the index was rewritten and `outstanding` is zero. A compaction that ran but had to leave some of its segments as they were — because a chunk's text could not be read back from storage just then — reports `false`, and the erasure stays owed until a later compaction discharges it. `chunks_reclaimed` is how many chunks the rewrite took off disk. `outstanding` is what the node still owes; watch it on `GET /v1/stats` under `lexical`.
- `documents_not_found` is reported rather than folded into success: a caller under an obligation needs to know this node never held the document instead of assuming it was removed.
- The `graph_*` fields are the graph half, below. `graph_erasure_complete` is the one to read: while it is `false` the reply is a `202`, not a `200`.

**The graph half.** A document that was ingested into the knowledge graph left two things there
that removing its chunks does not touch: the facts an extractor read out of it, and up to two
kilobytes of its text recorded against every entity it mentioned. Both carry a provenance id
derived from the document's key, so this endpoint submits one source-scoped graph obligation per
document it actually erased — including for a source-scoped request, whose documents the caller
never named. `graph_requests_submitted` is that count.

The obligations go to the namespace the document's facts were staged into, which the node works out
before it removes anything: the namespace the source was registered in, or `shared` for documents
supplied through `POST /v1/documents` in this process. A source the node can no longer place — one
deregistered since, or documents supplied before a restart — is withdrawn from every namespace that
exists on disk, `shared` included, rather than from a guess that could leave the facts where the
guess was wrong. A namespace with no directory has had nothing staged into it and is skipped, never
created. When several namespaces are visited, the `graph_*` fields are their combination: the
counts are summed, `graph_compacted` is true if any of them was rewritten, `graph_erasure_complete`
is true only if every one of them is done, and `graph_detail` joins their details with `; `.

Like every graph obligation it is recorded durably and discharged by a compaction, which the
policy schedules. So the reply is a **`202 Accepted`** with `graph_erasure_complete` false
whenever the graph still owes something, and a `200` only when both halves are done. That
distinction is the point: the content is out of the corpus either way, and a caller under an
obligation of their own must not read a `200` over an erasure that is still queued. `"compact":
true` discharges both halves before replying, which is what turns it back into a `200`.

A node serving no graph reports `graph_requests_submitted: 0` and `graph_erasure_complete: true`,
because nothing was ever extracted into one. A document counted in `documents_incomplete`
submits no graph obligation: withdrawing its facts while its text is still in storage is the
wrong half to erase first.

The request is safe to repeat. Nothing is removed from the registry until storage and the index are
done with it, so re-issuing a request that was interrupted finishes what it left.

**Error — `500 Internal Server Error`** — some of the content is still there.

```json
{
  "error": "Some documents could not be fully erased; repeat the request",
  "request_id": "5c2d9e40-7b1a-4f3e-8d62-91a0c4e7b3f5",
  "source_id": "project-docs",
  "documents_erased": 3,
  "documents_incomplete": 1,
  "chunks_not_removed": 2,
  "chunks_still_searchable": 0,
  "...": "the rest of the fields as above"
}
```

A document whose chunks would not all come out of storage or out of the index is counted in
`documents_incomplete`, and the reply is a `500`. `chunks_not_removed` says how many are still in
storage and `chunks_still_searchable` how many the lexical index still matches — two numbers
rather than one, because a chunk can be in both states and a single total would report twice as
much content left behind as there is. It is a failure rather than a partial success: the caller asked for content to be gone
and some of it is not. The remedy is to repeat the request, which is safe — the registry entry is
kept for exactly the documents that fell short, so the repeat can still name their chunks. A
caller looping a source erasure until `documents_remaining` reaches zero **must also watch
`documents_incomplete`**, or it will loop forever over documents the node keeps failing to erase.

**Error — `409 Conflict`** (`source_busy`) — a source-scoped erasure found a run of the source
still writing a document when the thirty-second wait for it ran out. Nothing was erased and no
receipt was recorded, because what the registry named at that moment would have missed the
document the run is finishing. If the source was registered it has been deregistered, and the
message says so; that stands. Repeat the request: the run stops at its next document, and the
repeat waits for it again.

The vector indexes are covered as well: each erased document's HNSW nodes are retired in every
segment's graph before the response is sent, so no vector query ranks them afterwards; only the disk
space they occupy waits for the graph's compaction.

Nor can it reach the source. A document erased here and still present in the directory or website it
was crawled from comes back on the next re-crawl — which is why a source-scoped erasure deregisters
the source, and why a document-scoped one is only half of an obligation if the source still serves
the document.

**Error — `400 Bad Request`**

```json
{"error": "'document_id' or a non-empty 'document_ids' array is required", "code": "invalid_request"}
```

The same `400` answers a body that is not JSON, a field of the wrong type, more than 1000 ids, or an
illegal `X-Excalibur-Namespace` header — the corpus has no namespaces, so the header is accepted
only as `shared` or left off. **`413 Payload Too Large`** — the body is over the request size limit.
**`405 Method Not Allowed`** — any method but `POST`. **`503 Service Unavailable`** — a
source-scoped erasure could not record the deregistration in the source catalog; the source comes
off the crawl before its documents go, so nothing has been erased and the request can be repeated
once the catalog is writable. A failure the node did not anticipate — including one recording the
graph obligation — is a bare `500` with the detail in the log.

**Error — `404 Not Found`** — the node was built without an erasure service, so the route is not
registered. Not the same as a document that does not exist, which is a `200` with
`documents_not_found`.

### Where an erasure stands

Every `POST /v1/erasure` answer begins with a `request_id`. That id reads the erasure back — after
the response, after the graph half is compacted, after a restart:

```bash
curl http://localhost:8080/v1/erasure/0b7e1f7a-3c1d-4e59-9a4f-2a6f1d0c9e11
```

```json
{
  "request_id": "0b7e1f7a-3c1d-4e59-9a4f-2a6f1d0c9e11",
  "state": "pending",
  "requested_at_ms": 1757808123456,
  "discharged_at_ms": null,
  "source_id": "project-docs",
  "scope": "document",
  "documents_erased": 1,
  "documents_incomplete": 0,
  "documents_not_found": 0,
  "documents_remaining": 0,
  "source_deregistered": false,
  "remaining": {"graph_requests_pending": 1, "lexical_reclamation_pending": false, "documents_incomplete": 0},
  "graph": [{"namespace": "shared", "requests": 1, "pending": 1, "discharged": 0, "namespace_dropped": false}]
}
```

`state` is the first of these that holds:

| State | Meaning |
|---|---|
| `incomplete` | A document the request named was still held when it answered `500`. Final for this id: the receipt names no documents, so it cannot see a retry finish them. Repeat the request and follow the repeat's `request_id` |
| `pending` | A graph obligation it queued has not been discharged yet |
| `applied` | Out of storage, the index and the graph, but the lexical index still keeps the removed chunks' bytes on disk until a compaction reclaims them |
| `discharged` | Nothing the request removed remains anywhere the node keeps it. `discharged_at_ms` says when, where the node can know (below) |

`discharged_at_ms` is null until the state is `discharged`, and is then the latest time a graph
obligation the request queued was discharged — or `requested_at_ms` when it queued none. It stays
null, for good, when that time is not recorded anywhere: when the request left a lexical
reclamation owed (the index drops an obligation once it is reclaimed and does not keep when), when
a namespace it queued obligations in has been dropped since, or when a graph obligation's completion
has fallen out of the 1024 its namespace's log keeps in full. Read it as "discharged, time unknown",
not as "not yet".

`remaining` counts what is still owed; `graph` lists each namespace the request queued graph
obligations in. A namespace dropped since (`DELETE /v1/graph/namespaces/{namespace}`) took
everything in it along, so its requests count as discharged and it reports
`namespace_dropped: true`. The lexical half is judged by time: the erasure counts as reclaimed once
the index holds no outstanding erasure recorded at or before it. An `applied` state can therefore
outlast its own reclamation while an older erasure still waits for a compaction, but it never
reports a reclamation that has not happened.

What answers is a receipt in `<data dir>/erasure-receipts`: the id, the time, the source, the scope,
the counts and the graph request ids — never a document id, a name, or any content, so asking
where an erasure stands can never bring back what it removed. The 1024 most recent receipts are
kept; an older id is `404`, as is an id the node never issued. A receipt that could not be written
does not undo the erasure: the answer still reports it, with `request_id: null`, and the failure is
in the log.

**Error — `400 Bad Request`** — the id is not one this node could have issued. **`405`** — any
method but `GET`. **`503 Service Unavailable`** — the node keeps no receipts (an embedded server
wired without them).

The graph route has its own readback, `GET /v1/graph/erasure/{request_id}`, for obligations recorded
with `POST /v1/graph/erasure`. It reads the namespace `X-Excalibur-Namespace` names — request ids
are per namespace — and answers `pending` or `discharged`, with `requested_at_ms`,
`discharged_at_ms`, the scope by id, and `remaining` while pending. The most recent 1024 completed
requests of each namespace keep that detail; an older one still answers `discharged`, with its
scope and timestamps null and `detail_retained: false`. An id the namespace never issued, or a
namespace that does not exist, is `404`.

A caller that does not hold the ids lists them instead, with the same header:

```bash
curl 'http://localhost:8080/v1/graph/erasure?state=pending&limit=100' \
  -H 'X-Excalibur-Namespace: acme'
```

```json
{"namespace": "acme",
 "requests": [{"request_id": 7, "state": "pending", "scope": "entity", "entity_id": 42,
               "requested_at_ms": 1756649000000, "discharged_at_ms": null,
               "detail_retained": true}],
 "count": 1, "total": 1, "next_cursor": null}
```

Each request is spelled exactly as the member route spells it, in id order — the order they were
accepted. `state` narrows the listing to `pending` or `discharged`; absent, it holds both. `limit`
is 100 by default and at most 1000, and a larger one is refused rather than trimmed; `cursor`
continues after the previous page's `next_cursor`, which is `null` on the last page, and `total`
counts the whole listing. It holds every outstanding obligation and the 1024 most recently
discharged — those whose scope and timestamps the log still keeps; an older one is not listed,
though its id still answers `discharged`. Nothing listed carries a name, only the ids a scope is
recorded by. A namespace that does not exist lists nothing, as one that never owed anything does,
and asking opens or creates nothing. **Error — `400`** — a `state`, `limit` or `cursor` that is
not one of those, or an unusable namespace header.

---

## Querying

### Request

`POST /v1/query` — send raw query text. On a node with an embedding model the server embeds it using the configured `excalibur.llm.embedding-model` (the same model used for ingestion) and runs the search; a node without one searches its BM25 index instead, as described under [Degraded retrieval](#degraded-retrieval--lexical-answers).

```bash
curl -X POST http://localhost:8080/v1/query \
  -H "Content-Type: application/json" \
  -d '{
    "query": "what is the system'\''s consistency model?",
    "top_k": 10,
    "threshold": 0.5,
    "timeout_ms": 5000,
    "include_partial_segments": true,
    "enable_llm_scoring": true,
    "llm_threshold": 0.3,
    "oversampling_factor": 2
  }'
```

| Field | Type | Default | Description |
|---|---|---|---|
| `query` | string | **required** | Raw query text. Embedded server-side; also used for LLM re-ranking when enabled. |
| `top_k` | int | `excalibur.query.top-k-default` (`100`) | Max results to return. At least 1 and at most `excalibur.api.max-top-k` (`1000`); outside that is a `400`. |
| `threshold` | float | `excalibur.query.threshold` | Minimum similarity score to include. Omitting it does not mean "no floor": the server's configured floor applies, `excalibur.query.threshold`, which is `0.0` - no filtering - unless the deployment raised it. |
| `timeout_ms` | int | `excalibur.visibility.query-timeout-ms` (`30000`) | Partial results returned if exceeded. Capped by `excalibur.api.max-query-timeout-ms` (`60000`); asking for more is a `400`. |
| `include_partial_segments` | bool | `true` | Include segments that are still indexing. |
| `enable_llm_scoring` | bool | `true` | Re-rank the top candidates with the LLM. On a vector answer the pipeline scores them; on a hybrid answer the fused list is scored after fusion; on a lexical answer the BM25 candidates are scored. `llm_scored` on the response says whether it happened. On a node with no chat model it has no effect and the field is named in `ignored_fields`; `coverage.degraded` stays `false`, because the node is running as configured rather than failing. |
| `llm_threshold` | float | `excalibur.llm.relevancy-threshold` (`0.3`) | Score a candidate must reach in the LLM re-rank to survive it, on every route. Outside `[0.0, 1.0]` is a `400`. Inert when no re-rank runs, and then named in `ignored_fields`: when `enable_llm_scoring` is false as well as when the node cannot score. |
| `oversampling_factor` | int | `2` | How many times the requested depth is ranked before the LLM re-rank narrows the list back down, on every route; it also widens each segment's HNSW search. Higher trades latency for recall. Named in `ignored_fields` only on a lexical answer with no scoring. Must be at least 1 and at most `excalibur.api.max-oversampling-factor` (16); outside that is a `400`. |
| `include_text` | bool | `false` | Return each result's text alongside its identifier. Every result then carries `text` (`null` when the node no longer holds that chunk) and `text_truncated`. Text past `excalibur.api.max-result-text-chars` (4096) is clipped. A node with no chunk storage answers `400`. |
| `offset` | int | `0` | Skip this many results before the page. A ranked index has no cursor to resume from, so the engine is searched to `offset + top_k` and the page sliced out of it — which is why `offset + top_k` must not exceed `excalibur.api.max-top-k` (1000); past it is a `400`. Negative is a `400`. |
| `explain` | bool | `false` | Say why each result was returned: `explain.signals` (each contributing signal's own rank and score) and `explain.matched_terms`. Needs chunk storage, and a query of at most 64 distinct terms; otherwise `400`. |
| `snippet` | bool | `false` | Return the part of the passage the query matched rather than the passage from its start. Requires `include_text: true`; without it, `400`. |
| `snippet_chars` | int | `min(320, ceiling)` | Width of that window. Requires `snippet`. Between 16 and `excalibur.api.max-result-text-chars`; outside is a `400`. |
| `source_ids` | string[] | every source | Search only the documents of these sources, on every route and every signal. A source is told from another whose id extends it — `team` from `team:wiki` — by the source each document was ingested under, not by its id's prefix. An id the node holds no source under contributes nothing rather than failing, so a scope over only such ids answers an empty page. At least one id when present, none blank or over 256 characters, and at most 1000 of them; otherwise `400`. `null` is the same as omitting it. |

### Why no client-side vectors?

The HTTP API intentionally does **not** accept pre-computed vectors. A vector is only meaningful in the embedding space of a specific model — if a client embeds with a different model than ingestion used, similarity scores become meaningless but still look plausible. Embedding is a server invariant, so the server owns both sides of it.

If you need custom embeddings (e.g., a local model, a different provider), change the server config — `excalibur.llm.embedding-base-url` (or `excalibur.llm.base-url` for both roles), `excalibur.llm.embedding-model`, and, only for a server that asks for one, `excalibur.llm.embedding-api-key` / `excalibur.llm.api-key` work with any OpenAI-compatible embedding API (OpenAI, Ollama, vLLM, TGI, etc.). See [Keyless local models](README.md#keyless-local-models).

### Response — `200 OK`

```json
{
  "query_id": "b3d9f4a0-1e2c-4a7b-9c3d-5e6f7a8b9c0d",
  "results": [
    {"document_id": "my-docs:guide.md:chunk:2", "score": 0.950000, "segment_id": 3},
    {"document_id": "my-docs:guide.md:chunk:7", "score": 0.910000, "segment_id": 3}
  ],
  "retrieval": "vector",
  "llm_scored": false,
  "coverage": {
    "total_segments": 1000,
    "active_segments": 950,
    "indexing_segments": 40,
    "warming_segments": 10,
    "compacting_segments": 0,
    "tombstoned_segments": 0,
    "estimated_corpus_coverage": 1.0000,
    "segments_searched": 1000,
    "segments_excluded": 0,
    "segments_with_errors": 0,
    "segments_timed_out": 0,
    "tail_scan_entries": 12500,
    "degraded": false
  },
  "ignored_fields": [],
  "page": {"offset": 0, "limit": 2, "returned": 2, "next_offset": 2},
  "result_total": {"value": 2, "relation": "at_least"},
  "timed_out": false,
  "cancelled": false,
  "from_cache": false,
  "query_time_ms": 42
}
```

Key fields:

- **`query_id`** — Server-generated UUID for this query. Pass it to `DELETE /v1/query/{query_id}` to cancel mid-flight.
- **`results`** — Each item has `document_id` (string), `score` (float, six decimal places) and `segment_id` (int). `document_id` is the identifier ingestion assigned, `sourceId:documentId:chunk:N` — the chunk that matched, for a vector hit exactly as for a BM25 one; it is always a JSON string, never a bare number, and it is never the HNSW node id, which compaction renumbers. A vector hit whose graph node has no chunk identity — its segment's node-to-chunk mapping is missing or damaged — is dropped before the page is cut, so the page is still filled from results that do have one; each drop sets `coverage.degraded`, counts in `excalibur_query_unnamed_results_dropped_total`, and names its segment in the node's log. Text is not returned unless the request asked for it — send `"include_text": true` and every result also carries `text` and `text_truncated`; add `"snippet": true` for the part of the passage the query matched, and `"explain": true` for why the result is there at all.
- **`retrieval`** — Which signals answered: `"hybrid"`, `"vector"` or `"lexical"`. Always present, on every path. It also tells you how to read `score`, because the three have no common scale — see [Hybrid retrieval](#hybrid-retrieval--both-signals).
- **`llm_scored`** — `true` when a relevancy model reordered this answer. `score` is then the model's judgement between 0 and 1 for each result it judged, and not a similarity or a rank sum. It is set on every route: a vector answer is scored before it leaves the pipeline, a hybrid answer after fusion, a lexical answer over its BM25 candidates. `false` when scoring was not asked for, the node has no chat model, or the model failed or ran out of time. In that last case `coverage.degraded` is `true` and the results are in retrieval order.
- **`coverage.estimated_corpus_coverage`** — Fraction of the live corpus this query actually read. Segments it did not read (`segments_excluded`), that failed (`segments_with_errors`) or that did not answer in time (`segments_timed_out`) each reduce it, and each is counted once. < 1.0 during cold-start or heavy ingestion. Use this to decide whether to retry.
- **`coverage.segments_excluded`** — Live segments this query did not read for a reason that is not a failure. Two things land here: segments held back because `include_partial_segments` was `false`, which is your own choice; and segments with no vector index to search, which is the node's — their entries are in storage and no graph speaks for them. If you sent `include_partial_segments: true` and this is not zero, it is the second, and the node's log says which segments and why.
- **`coverage.tail_scan_entries`** — How many entries this query read straight from segment write-log tails, i.e. entries that are already stored and searchable but not yet built into an HNSW graph. It is a freshness signal, not a fault: a steady non-zero value under ingestion is normal, and a large one means the tail scan is doing work the graph would otherwise do faster. If a tail scan has to stop early, `degraded` says so.
- **`coverage.degraded`** — `true` when this answer is not what a fully healthy node would have returned. Four things set it: `estimated_corpus_coverage` below the node's threshold; a segment that errored; a segment that did not answer in time; and a segment whose write-log tail scan stopped early, which is the one case the counts above cannot show you — it is neither an error nor a timeout, its results are kept, and `segments_searched` still counts it, so without this flag the response would claim the whole corpus was read. It is also set when `enable_llm_scoring` was honoured and the relevancy model failed or ran out of time, so the answer kept its retrieval order; when a result was dropped for having no chunk identity; and on every lexical answer, which came from one signal — see [the lexical answer](#degraded-retrieval--lexical-answers). `degraded` never means the results are wrong; it means they are partial or ranked by a weaker signal, so retrying is worth considering.
- **`ignored_fields`** — the fields you sent that this answer accepted and did not act on. It is on every answer, empty included, on every route. See [the lexical answer](#degraded-retrieval--lexical-answers) and [hybrid retrieval](#hybrid-retrieval--both-signals) for which fields each route can leave unacted on.
- **`timed_out`** — `true` if the timeout was hit. Partial results may still be returned (best-effort).
- **`cancelled`** — `true` exactly when `DELETE /v1/query/{query_id}` withdrew this query, which is
  exactly when that call answered `"cancelled": true`. A withdrawn query answers with no results and
  `coverage.degraded: true`, on every route and however far its search had got — a search that had
  already finished included, since a withdrawn question is not answered, not even in part. Without
  this field that answer is indistinguishable from a query that searched the whole corpus and
  matched nothing.
  It is separate from `timed_out` on purpose: a deadline the server missed and a request you
  withdrew are different events, and only one of them is the server's to answer for.
- **`from_cache`** — `true` when this answer came out of the query result cache instead of being
  searched for. On every answer, `false` included, because it is what makes `query_time_ms`
  readable: on a hit that number is how long this request took, not how long the search took,
  and without this beside it a cache hit looks like a search that suddenly got faster. Always
  `false` on a node with `excalibur.query.cache.enabled=false`, which is the default; otherwise it
  can be `true` on every route. A cached answer is never a stale one — see
  [the query cache](#the-query-cache) — and an answer that is the product of a moment's trouble is
  never cached at all, so that trouble cannot be replayed as a persistent fault. See the cache
  section for exactly which answers those are.
- **`page`** — `offset`, `limit`, `returned` and `next_offset` for the page you got. Present on
  every answer, including the empty one a timed-out or cancelled query returns, so a caller never
  has to branch on whether it is there. `next_offset` is `null` unless the engine actually filled
  the depth it was searched to.
- **`result_total`** — `{"value": N, "relation": "exact" | "at_least"}`. It is `exact` only when
  the engine came back *shallower* than the depth it was asked for **and** the search reached the
  whole corpus — `estimated_corpus_coverage` at 1.0, nothing excluded, nothing errored, nothing
  timed out, not cancelled. Otherwise `at_least`, which is a lower bound and not a count.
  So `{"value": 0, "relation": "exact"}` means *nothing matched*; `{"value": 0, "relation":
  "at_least"}` means *the node could not establish that*. The two are different answers and a
  single integer cannot tell them apart, which is why this is an object. Note it is deliberately
  **not** keyed off `coverage.degraded`: on the lexical path `degraded` also means "fewer signals
  ran", which would make that path never able to report an exact total. An answer a relevancy
  threshold shortened is `exact` only when retrieval had also run out of candidates; otherwise its
  total is `at_least`, because the model judged only the candidates it was shown.
  A document being rewritten is left out of every answer until its new version is published, and
  a vector, BM25 or hybrid search that left one out fills the page from the matches below it —
  ranking deeper, no deeper than `excalibur.api.max-top-k` and inside the request's deadline — so
  neither a short page nor an `exact` total is caused by withholding. A vector answer is `exact`
  only when every segment ran out of matches before the depth it was asked for.
- **`explain`** (per result, only with `"explain": true`) — `signals` is a list of
  `{"signal", "rank", "score"}`, one per contributing signal (`vector` or `bm25`), giving that
  signal's own `rank` (absolute, from the start of the whole ranking, not of the page) and `score`
  **on that signal's own scale**: a similarity for `vector`, and for `bm25` whatever the lexical
  service returns, which is its own internal fused score when more than one ranker contributed.
  The top-level `score` remains the fused rank sum and is not comparable with either — unless
  `llm_scored` is `true`, when it is the model's judgement.
  `matched_terms` are the terms of the query as you typed it that occur in the passage, whole-word
  and case-insensitive, in the order you typed them — computed the same way on every retrieval
  path, so a vector-only answer explains its matches too.
- **`query_expansion`** (response level, only with `"explain": true`) — what the query was widened
  with, once for the answer rather than per result: `{"status", "terms", "terms_truncated"}`, where
  `terms` lists each term added to the typed query as `{"term", "weight"}` and `terms_truncated` is
  `true` when the expander produced more than the 32 reported. `status` is `applied`, `not_applied`,
  `fell_back` or `unreported`. `fell_back` means the node meant to widen the query and could not —
  the model failed, ran out of time or answered with nothing usable — so it was searched as typed,
  with an empty `terms`. `unreported` means *this node cannot say* — no expander is wired, or no
  query-widening signal ran — which is a different fact from "the query was not widened". The
  report is read from the expansion the answer was searched with, which a cached answer keeps, so
  explaining an answer never calls the model again.
- **`text_offset`** and **`highlights`** (per result, only with `"snippet": true`) — where the
  returned window starts in the chunk, and where the matched terms sit inside the window
  (`start`/`length`, relative to the `text` you were given). The window is a verbatim substring
  with no ellipsis and no markup, so those offsets stay meaningful. `include_text` on its own is
  unchanged: the chunk from the start, `text` and `text_truncated`, and neither new field.

### Timeout response — still `200 OK`

Timeouts are a normal outcome, not an error, so partial results still return with HTTP 200 and `"timed_out": true`:

```json
{
  "query_id": "f12c8d34-5678-4abc-9def-0123456789ab",
  "results": [
    {"document_id": "my-docs:runbook.md:chunk:0", "score": 0.880000, "segment_id": 11}
  ],
  "retrieval": "vector",
  "llm_scored": false,
  "coverage": {
    "total_segments": 1024,
    "active_segments": 1024,
    "indexing_segments": 0,
    "warming_segments": 0,
    "compacting_segments": 0,
    "tombstoned_segments": 0,
    "estimated_corpus_coverage": 0.5000,
    "segments_searched": 512,
    "segments_excluded": 0,
    "segments_with_errors": 0,
    "segments_timed_out": 512,
    "tail_scan_entries": 0,
    "degraded": true
  },
  "ignored_fields": [],
  "page": {"offset": 0, "limit": 10, "returned": 1, "next_offset": null},
  "result_total": {"value": 1, "relation": "at_least"},
  "timed_out": true,
  "cancelled": false,
  "from_cache": false,
  "query_time_ms": 5000
}
```

### Degraded retrieval — lexical answers

A node started without an embedding endpoint still chunks, stores and indexes what it ingests; it
just indexes for BM25 rather than for vectors. `/v1/query` answers from that index, with the same
status code and the same coverage block, plus a `retrieval` field naming the path taken:

```json
{
  "query_id": "8d190cb4-8171-4561-a2bb-8d7cce1ecdde",
  "results": [
    {"document_id": "project-docs:a.md:chunk:0", "score": 0.016393}
  ],
  "retrieval": "lexical",
  "llm_scored": false,
  "coverage": {
    "total_segments": 1,
    "active_segments": 1,
    "indexing_segments": 0,
    "warming_segments": 0,
    "compacting_segments": 0,
    "tombstoned_segments": 0,
    "estimated_corpus_coverage": 1.0000,
    "segments_searched": 1,
    "segments_excluded": 0,
    "segments_with_errors": 0,
    "segments_timed_out": 0,
    "tail_scan_entries": 0,
    "degraded": true
  },
  "ignored_fields": ["threshold"],
  "page": {"offset": 0, "limit": 10, "returned": 1, "next_offset": null},
  "result_total": {"value": 1, "relation": "exact"},
  "timed_out": false,
  "cancelled": false,
  "from_cache": false,
  "query_time_ms": 0
}
```

Three differences from a vector answer:

- **`degraded` is always `true`,** even at full coverage. The answer is real; it came from one
  signal where a fully configured node fuses several, and that is worth telling a caller.
- **`segment_id` is absent from each result.** The lexical store has no HNSW segment to name.
- **`ignored_fields` names what this path could not honour.** `threshold` and
  `include_partial_segments` steer vector search, which this path does not have.
  `enable_llm_scoring`, `llm_threshold` and `oversampling_factor` appear only when the node has no
  chat model to score with; with one, the BM25 candidates are scored exactly as a vector answer's
  are. Fields are still validated and still refused if out of range; the list is how you find out
  one changed nothing. It names only fields you sent, and `query`, `top_k` and `timeout_ms` are
  honoured and never appear in it.

Scores are reciprocal-rank sums, small and near zero — the lexical rankers are fused by rank even
when only one contributes — so they are not comparable to a vector answer's scores. Rank them; do
not threshold them against a number tuned on the vector path. That is why `threshold` is reported
as ignored rather than applied. With `llm_scored: true` a score is instead the model's 0–1
judgement, and `llm_threshold` is what filtered it.

Two ways to reach this path. With no model in use it is plain BM25 — the startup log says so. With
a chat endpoint and `excalibur.llm.embeddings-enabled=false` the chat model is kept and spent on expanding the
query instead of on embedding every document, which is the deployment this path was built for: a
few dozen generated tokens per query against billions of embedded tokens per corpus.

A node that does embed its corpus answers here too, one query at a time, when its vector half
cannot answer: the embedding endpoint fails or misses the deadline, or the pipeline does - a missed
deadline only on a node that fuses, since with `excalibur.query.hybrid-retrieval=false` no BM25
search was running and none can start once the deadline is spent. That answer has the same shape, with `timed_out` saying whether a deadline was the cause — see
[Hybrid retrieval](#hybrid-retrieval--both-signals) for each case.

### Hybrid retrieval — both signals

A node with an embedding model indexes its chunks twice: into the HNSW graphs vector search reads,
and into the inverted index BM25 reads. The second is written, compacted and erasure-swept whether
or not a query consults it. So by default `/v1/query` consults it: both signals run — concurrently,
since BM25 needs no embedding — and their rankings are fused by reciprocal rank.

```json
{
  "query_id": "3f8a1b2c-4d5e-4f60-8a91-2b3c4d5e6f70",
  "results": [
    {"document_id": "kb:log4j.md:chunk:4", "score": 0.032522, "segment_id": 3, "signals": ["vector", "bm25"]},
    {"document_id": "kb:cve.md:chunk:0", "score": 0.016393, "segment_id": null, "signals": ["bm25"]},
    {"document_id": "kb:jvm.md:chunk:2", "score": 0.016129, "segment_id": 7, "signals": ["vector"]}
  ],
  "retrieval": "hybrid",
  "llm_scored": false,
  "coverage": { "...": "as on the vector path" },
  "ignored_fields": [],
  "page": {"offset": 0, "limit": 3, "returned": 3, "next_offset": 3},
  "result_total": {"value": 3, "relation": "at_least"},
  "timed_out": false,
  "cancelled": false,
  "from_cache": false,
  "query_time_ms": 48
}
```

What is different from a vector answer:

- **`score` is a sum of reciprocal ranks, not a similarity.** Fusion reads position, never
  magnitude, because a BM25 score of 31.7 and a cosine of 0.91 have no common scale and any
  attempt to give them one is a calibration that goes stale as the corpus changes. The numbers
  are small and near zero by construction; rank them, do not threshold them. `threshold` is
  still applied — by the pipeline, to the vector signal, before fusion — so it keeps meaning
  exactly what it meant, on the stage it always acted on. It does not reach the BM25 signal,
  which has no similarity to compare it against, so a result carrying only `"bm25"` in its
  `signals` was never tested against it. Set `excalibur.query.hybrid-retrieval=false` if every
  result must have cleared the floor.
- **A result both signals returned outranks one a single signal loves.** That is what fusion is
  for: agreement between independent signals is different evidence from a high score from one.
- **`signals` names which signals returned each result,** best rank first.
- **`segment_id` is `null` for a result only BM25 found.** It was never in a vector segment, and
  naming one would invent a provenance it does not have.
- **LLM scoring runs after fusion.** With `enable_llm_scoring` the fused candidates are judged
  together and `llm_threshold` filters them, so a result only BM25 found is tested too.
  `query_time_ms` covers the whole request.

Neither signal is allowed to fail the query, and that runs both ways.

- **BM25 breaks, or misses the budget.** The vector answer stands and the response reports
  `"retrieval": "vector"`.
- **The vector pipeline reaches its deadline with partial results.** The pipeline hands back what
  it had found, and that is still fused with BM25: the answer says `"retrieval": "hybrid"` with
  `"timed_out": true` and `coverage.degraded: true`, because both signals did contribute.
- **The embedding endpoint misses the deadline, or the pipeline hands back nothing in time.** You
  get the answer BM25 already finished, with `"retrieval": "lexical"` and `"timed_out": true` — the
  request did miss its deadline, and it was answered by fewer signals than this node has, so both
  are said. If BM25 had not finished either, the response is the empty timeout answer.
- **The embedding endpoint fails** — refuses the key, is behind an open circuit breaker, answers
  `429` or `5xx`, or returns a vector with no usable values — **or the pipeline fails.** The query
  is answered from BM25 with `"retrieval": "lexical"`, `"timed_out": false` and
  `coverage.degraded: true`. Only when BM25 cannot answer either is it a `500` or `503`.
- **The node is saturated.** Concurrent BM25 searches are capped at one per core, and never
  below two, because a search inside the lexical engine does not stop when its request does; past that cap the second
  signal is shed for that request and the answer comes from vector search. On a node with both
  signals this is load shedding, not an error, and `retrieval` is the only place it shows. A node
  with no embedding client has nothing to shed to, and answers `503` — see
  [Error responses](#error-responses).
- **You cancel with `DELETE /v1/query/{query_id}`.** Both halves stop and nothing is returned,
  including from the half that had finished: a withdrawn question is not answered.

In every case `retrieval` names the signals that actually ran, never a fusion that did not.

Set `excalibur.query.hybrid-retrieval=false` for vector-only ranking, which is what a deployment
with a threshold tuned against cosine scores wants. The key has no effect on a node holding only
one signal. It turns off fusion, not the lexical index: when the vector half fails on such a node,
a BM25 search is started then — under the same concurrency cap, and within what is left of the
request's deadline — and answers with `"retrieval": "lexical"` exactly as above. After a missed
deadline there is nothing left to run one in, so a vector-only node's timeout answer is the empty
one.

The BM25 half of a hybrid query is not expanded by default. Query expansion is what carries the
meaning of a question when there are no vectors, and here there are — so the lexical signal
matches the words as typed, which makes it weaker than the same node would run with no embedding
model at all. Whether that trade pays depends on the corpus, so
`excalibur.query.expand-hybrid-queries=true` expands the lexical half as well, at one extra chat
call per query. It requires a chat endpoint in use. The retrieval harness in `excalibur-bench`
measures the two side by side on your corpus; see
[Evaluating it](README.md#evaluating-it).

However it is reached, an expansion call waits at most `excalibur.query.expansion-timeout-ms` and
never more than half of the budget the BM25 search was started with: what `timeout_ms` leaves,
less relevancy scoring's share when the answer is to be scored. The other half is kept for the
search, so a slow model cannot leave BM25 less time than the expansion took. A model that fails,
runs out of that time or answers with nothing usable leaves the query searched as typed; the answer
still comes back, is not cached, reports `query_expansion.status: "fell_back"` when explained, and
on a hybrid answer marks `coverage.degraded: true`.

A query longer than `excalibur.api.max-query-chars` is refused, on every route; there is no
second, shorter bound for expansion. A hybrid answer carries `ignored_fields` like every other:
`threshold` and `include_partial_segments` are applied to the vector signal before fusion, so they
never appear in it, and the scoring fields appear only when the answer is not scored:
`enable_llm_scoring` on a node with no chat model, `llm_threshold` whenever no re-rank runs.

### The query cache

Off by default. `excalibur.query.cache.enabled=true` lets a repeated identical query be answered
without searching again; `from_cache` on the answer says when that happened.

**A cached answer is never a stale one.** Before every lookup the node reads a fingerprint of the
live corpus, and an entry is served only to a lookup presenting the identical fingerprint — so a
cache hit is a proof that nothing the answer was computed against has changed, not a bet that
nothing has. When anything moves, every entry is discarded rather than the one that was looked
up, because the thing that changed was the corpus and not one question about it.

The fingerprint is not the visibility epoch, which would be both too strict and too loose. Too
strict because the epoch advances on a timer whether or not a byte was written, so entries would
expire within one `excalibur.visibility.epoch-tick-ms` and the cache would never pay. Too loose
because the epoch fixes which *segments* are visible, not their contents: two queries at one
epoch legitimately differ once a write log has grown, and HNSW integration and segment compaction
advance no epoch at all. What is fingerprinted instead is each visible segment's own account of
itself — the epochs it was created and tombstoned at, its modification epoch, its live and total
entry counts, its tombstone count, its write-log head, its lifecycle state, its last compaction,
and its graph's integrated offset, node count, encoded-vector count and tombstone generation —
each read through the same accessor the query path reads it through, which is what makes the
fingerprint move exactly when an answer would.

Vector, hybrid and lexical answers are all cached, after relevancy scoring, keyed on everything
that changes the answer — the query, the route, the depth and every scoring and filtering field.
A lexical or hybrid answer is fingerprinted twice: the segments as above, and the lexical index as
the search sees it — the manifest entries visible at the query's epoch on the native engine, the
reader version on Lucene — so an epoch crossing a manifest entry discards it like any other change.
The query captures one epoch when it arrives, and the fingerprints, the vector half and every BM25
ranking all read at it, so an answer is stored under the corpus it was computed from even when a
publication lands while it runs.

Three things are deliberately never cached:

- **Result text, snippets and explanations.** Read from chunk storage on every answer, so quoted
  text can never be stale.
- **Answers that are the product of a moment's trouble.** A vector or hybrid answer is not
  stored when it is degraded, timed out or cancelled, or when its relevancy scoring fell back or ran
  out of time. A lexical or hybrid answer is not stored when its query expansion fell back to the
  query as typed: the next caller asking is owed the widened search. A lexical answer is not stored
  when it timed out or was cancelled, when its scoring fell back, or when it read less than the
  whole index. Its `degraded` flag alone does not stop it:
  that flag is set on every lexical answer, saying the answer came from one signal, and is not a
  sign of trouble on a node that has only that one. And an answer from BM25 standing in for a
  failed vector half is never stored, because it is not the answer the node's cache key names.
  Enforced where entries are stored rather than at each call site, so no path can forget it.
- **Anything at all, when either fingerprint cannot be read.** "I could not check whether anything
  changed" is not evidence that nothing did, so the cache stands aside for that request.

The cache key is the whole request — query text, `top_k`, `offset`, `threshold`,
`include_partial_segments`, the LLM scoring settings, the presentation flags — plus a SHA-256 of
the presented bearer token, never the token itself. One shared token costs nothing in hit rate;
several partition the cache automatically rather than letting one caller read another's answers.
`timeout_ms` is deliberately not part of it: a deadline does not change the correct answer, and
nothing from an unfinished search is ever stored.

Size it in entries, not bytes: `excalibur.query.cache.max-entries`, default 1024. Watch
`queryCache` on `/v1/stats` — `evictions` climbing means it is too small for the traffic, while
`invalidations` climbing means the corpus is moving faster than the same question comes back, and
no size fixes that one.

### Error responses

**`400 Bad Request` — missing `query` field**

```json
{"error": "Bad Request: Field 'query' is required and must be non-empty", "code": "invalid_request"}
```

**`400 Bad Request` — `query` longer than `excalibur.api.max-query-chars`**

```json
{"error": "Bad Request: Field 'query' must be at most 8192 characters: 40000", "code": "invalid_request"}
```

The query text is the body of the embedding call, and on the lexical path of the expansion call as
well, so its length is an outbound request the caller sizes. The default is four times a chunk,
which is the largest unit anything in the index was embedded as.

**`503 Service Unavailable` — no retrieval path configured**

```json
{"error": "Server is not configured for text queries: this node has neither an embedding client nor a lexical index, so there is no index to search. Configure an embedding endpoint (excalibur.llm.embedding-base-url or excalibur.llm.base-url, with excalibur.llm.api-key for the hosted default) so the server can embed queries with the same model that ingestion uses, or see the startup log for why the chunk lexical index was not opened.", "code": "not_configured"}
```

A missing embedding endpoint alone does not produce this: without one the node answers from BM25
instead — see **Degraded retrieval** above. Reaching 503 means the chunk lexical
index failed to open as well. The body names the configuration key and nothing else — no paths,
no exception text — so it stays safe to return to an unauthenticated caller while still being
actionable; the reason the index would not open is in the startup log.

**`400 Bad Request` — `explain` or `snippet` on a query of more than 64 distinct terms**

```json
{"error": "Bad Request: the query holds 71 distinct terms and at most 64 can be explained or highlighted: shorten the query, or drop 'explain' and 'snippet'", "code": "invalid_request"}
```

Each term is looked for in every returned passage, so the count bounds the work a single request
can ask for. Without `explain` and `snippet` the query is not held to it.

**`413 Payload Too Large` — the body is over 1 MB**

```json
{"error": "Request body too large (max 1048576 bytes)", "code": "payload_too_large"}
```

**`500 Internal Server Error` — the search failed**

```json
{"error": "Query execution failed", "code": "internal_error"}
```

The vector half failed and BM25 could not answer in its place, or, on a node with no embedding
client, the BM25 search itself failed. The reason is in the node's log, not the body.

**`503 Service Unavailable` — the query service is saturated**

```json
{"error": "Query service is saturated", "code": "saturated"}
```

Only on a node with no embedding client: BM25 is its only signal, and every permit for a
concurrent BM25 search is taken. Retry with backoff. A node that also has vector search sheds the
BM25 half instead and answers from vectors.

**`503 Service Unavailable` — the query service is not available**

```json
{"error": "Query service is not available", "code": "unavailable"}
```

The embedding came back unusable and BM25 could not answer in its place, or the node is not ready
to search. Retry against a node that is up.

**`503 Service Unavailable` — the query was interrupted by shutdown**

```json
{"error": "Query interrupted", "code": "shutting_down"}
```

The node stopped the request while shutting down. Retry against another node.

**`401 Unauthorized` — missing or wrong bearer token**

```json
{"error": "Authentication failed", "code": "unauthorized"}
```

**`429 Too Many Requests` — rate limit exceeded**

```json
{"error": "Rate limit exceeded", "code": "rate_limited"}
```

Carries a `Retry-After` header. Reads and mutations have separate budgets.

**`405 Method Not Allowed` — a method other than POST or DELETE**

```json
{"error": "Method Not Allowed - Use POST for queries, or DELETE /v1/query/{query_id} for cancellation", "code": "method_not_allowed"}
```

Unauthenticated, and charged against the read budget: which handler serves a request is decided
before its token is, so an uncharged 405 would be free to send.

### Read a result's text

A search answers with chunk identifiers. `include_text` on the query returns the text alongside
them, clipped to `excalibur.api.max-result-text-chars`. These routes read it back on its own —
for a caller that kept identifiers from an earlier search, or that wants the text for a page of
results without re-running the query.

One chunk:

```bash
curl -G http://localhost:8080/v1/documents \
  -H "Authorization: Bearer $EXCALIBUR_API_AUTH_TOKEN" \
  --data-urlencode "document_id=notes:handbook.md:chunk:2"
```

A page of them — a search returns `top_k` identifiers at once, and resolving them one at a time
turns one answer into `top_k` round trips:

```bash
curl -X POST http://localhost:8080/v1/documents/fetch \
  -H "Authorization: Bearer $EXCALIBUR_API_AUTH_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"document_ids": ["notes:handbook.md:chunk:2", "notes:handbook.md:chunk:3"]}'
```

```json
{"documents": [
   {"document_id": "notes:handbook.md:chunk:2", "text": "...", "text_truncated": false},
   {"document_id": "notes:handbook.md:chunk:3", "text": null, "text_truncated": false}],
 "documents_not_found": 1}
```

Every identifier asked for comes back, in the order asked, whether or not the node holds it: a
caller that named three and received two cannot tell which was dropped. `text` is `null` for one
the node does not hold — usually a chunk erased but not yet compacted out of the vector index —
or whose document is being rewritten at that moment, which would otherwise be part of one version
and part of the next; `documents_not_found` counts them. Read it again once the rewrite is
published. A miss is not a `404`: the request is for a set, and part of
a set being absent does not make the request wrong.

The identifier goes in a query parameter or a JSON array rather than in the path because a chunk
identifier is built from a source id, a document path and an ordinal, so it routinely contains both
colons and slashes.

**Bound** — `POST /v1/documents/fetch` accepts at most `excalibur.api.max-top-k` (1000)
identifiers, so one page of results is always fetchable in one request.

**Error — `400 Bad Request`** — a `GET` naming no `document_id`, a `POST` naming none, more than the
bound, an empty identifier in the array, or the same identifier twice. A repeat is refused rather
than answered twice, because otherwise the bound would limit how many identifiers are named and not
how much text comes back. **`413 Payload Too Large`** — the body is over the request size limit.

### List what the node holds

The two routes above read a chunk whose identifier you already have. This one produces the
identifiers. It reads the document registry — the record of what was ingested, under which chunk
ids, which is also what change detection and `POST /v1/erasure` resolve against — so it answers
"what is in this node" for a corpus nobody has a manifest of, including everything ingested before
the last restart.

```bash
curl -G http://localhost:8080/v1/documents/list \
  -H "Authorization: Bearer $EXCALIBUR_API_AUTH_TOKEN" \
  --data-urlencode "source_id=notes" \
  --data-urlencode "limit=2"
```

```json
{"documents": [
   {"source_id": "notes", "document_id": "appendix.md", "chunk_count": 1,
    "chunk_ids": ["notes:appendix.md:chunk:0"], "content_length": 1840,
    "content_hash": "913472233", "last_modified_ms": 1757808000000,
    "indexed_at_ms": 1757808123456},
   {"source_id": "notes", "document_id": "handbook.md", "chunk_count": 2,
    "chunk_ids": ["notes:handbook.md:chunk:0", "notes:handbook.md:chunk:1"],
    "content_length": 8241, "content_hash": "771002914",
    "last_modified_ms": 1757807000000, "indexed_at_ms": 1757808123999}],
 "total": 7, "returned": 2, "next_cursor": "bm90ZXMgaGFuZGJvb2subWQ"}
```

Pass `next_cursor` back as `cursor` for the following page, and stop when it comes back `null` —
that is the only termination condition to check. A cursor rather than an offset because the
registry is written to while it is read: an offset into a set that is growing repeats and skips
documents between two requests that asked for adjacent pages. The cursor is opaque; do not
construct one.

`total` counts the whole filtered set rather than the page, so a caller knows how far it has to
walk before it starts.

`content_hash` is a string, not a number. It is a 64-bit xxHash and spans the whole positive
`long` range, and a JSON parser backed by doubles — JavaScript, `jq` by default — silently rounds
anything past 2^53. A reconciler comparing a rounded hash against a recomputed one re-ingests the
same documents forever.

**Parameters** — `source_id` narrows to one source; an id nothing is registered under is an empty
page rather than a `404`, because documents outlive the registration that created them (`DELETE
/v1/ingest` keeps them), so "this source holds nothing" is an answer. A blank `source_id=` is no
filter at all. `limit` defaults to 100 and is capped at 1000.

**Bound** — a page also ends at 20 000 chunk ids, whichever comes first. A document may hold
thousands of chunks, so a page counted only in documents bounds nothing; `returned` below the
`limit` you asked for with a non-null `next_cursor` means the chunk budget cut the page, not that
the walk is over. A single document over the whole budget is still returned on its own, so the
walk always advances.

**Error — `400 Bad Request`** — a `limit` below 1, above the cap or not a whole number, a
`source_id` that is not a valid source id, or a `cursor` this node did not issue. A limit above the cap is refused rather than trimmed: a caller paging by the
limit it asked for would otherwise skip the documents it never received.

**Error — `404 Not Found`** — the node keeps no document registry, so it has no record to read
back. An empty listing would be indistinguishable from an empty corpus.

### Read one document whole

`document_id`, with the `source_id` it belongs to, turns the listing into a read of that one
document: its fields and its chunks in the order it was chunked.

```bash
curl -G http://localhost:8080/v1/documents/list \
  -H "Authorization: Bearer $EXCALIBUR_API_AUTH_TOKEN" \
  --data-urlencode "source_id=notes" \
  --data-urlencode "document_id=handbook.md" \
  --data-urlencode "include_text=true"
```

```json
{"source_id": "notes", "document_id": "handbook.md", "chunk_count": 2,
 "content_length": 8241, "content_hash": "771002914",
 "last_modified_ms": 1757807000000, "indexed_at_ms": 1757808123999,
 "chunks": [
   {"position": 0, "chunk_id": "notes:handbook.md:chunk:0", "text": "# Handbook ...", "text_truncated": false},
   {"position": 1, "chunk_id": "notes:handbook.md:chunk:1", "text": "## Leave ...", "text_truncated": false}],
 "returned": 2, "next_cursor": null}
```

`limit` counts chunks. Without `include_text` a page carries ids only, defaults to 100 and is
capped at 1000. With it, each chunk also carries its text — clipped at
`excalibur.api.max-result-text-chars` with `text_truncated` saying so, and `null` for a chunk the
node no longer holds or whose document is being rewritten at that moment — and a page is capped at
`excalibur.api.max-top-k`, the bound on one
`POST /v1/documents/fetch`, because it is the same read.

Page with `next_cursor` as above. The cursor carries the document's version - its content hash and
when it was indexed, so the same bytes read again as other text count as a new version: a document re-ingested between two pages has different chunks, and continuing it by position would splice two
versions, so the old cursor is refused with **`409 Conflict`** and the read starts again.

**Error — `400 Bad Request`** — `document_id` without `source_id` (a document id is unique only
within its source), `include_text` that is neither `true` nor `false` or given without
`document_id`, `include_text=true` on a node that cannot read chunk text, a limit below 1 or over
the cap, or a cursor issued for the listing rather than for a document.
**`404 Not Found`** — the source holds no such document.

### Cancel a query


**Request**

```bash
curl -X DELETE http://localhost:8080/v1/query/b3d9f4a0-1e2c-4a7b-9c3d-5e6f7a8b9c0d
```

**Response — `200 OK`** (cancellation signalled successfully)

```json
{"cancelled": true, "query_id": "b3d9f4a0-1e2c-4a7b-9c3d-5e6f7a8b9c0d"}
```

**Response — `200 OK`** (query was already cancelled by a prior request)

```json
{"cancelled": false, "query_id": "b3d9f4a0-1e2c-4a7b-9c3d-5e6f7a8b9c0d", "message": "Query was already cancelled"}
```

**Response — `200 OK`** (query completed between lookup and cancel — race)

```json
{"cancelled": false, "query_id": "b3d9f4a0-1e2c-4a7b-9c3d-5e6f7a8b9c0d", "message": "Query completed before cancellation"}
```

**Response — `404 Not Found`** (unknown or already-completed query)

```json
{"error": "Query not found or already completed", "code": "query_not_found"}
```

**Response — `405 Method Not Allowed`** (no query ID in the path)

```json
{"error": "Method Not Allowed - Use POST for queries, or DELETE /v1/query/{query_id} for cancellation", "code": "method_not_allowed"}
```

`DELETE /v1/query` names the collection, which serves only `POST`, so it is answered by the routing
before authentication, with `Allow: POST`.

Use the `query_id` returned in the original query response. Cancellation is cooperative and
propagates through all query pipeline stages, both signals of a hybrid query, and the relevancy
model. The two answers agree: when this route answers `"cancelled": true`, the query's own response
is `200` with `"cancelled": true`, no results, `coverage.degraded: true` and
`coverage.estimated_corpus_coverage` of `0` — on the vector, hybrid
and lexical routes alike, and even when the search had already finished, because the query's answer
is written only once it can no longer be withdrawn. When this route answers `"cancelled": false` or
`404`, the query was not withdrawn and answers as it would have. A query that misses its deadline
is never reported cancelled, and is not "already cancelled" to this route.

A graph question from `POST /v1/graph/query` is cancelled the same way, by the `query_id` its
response carries or `/v1/query/status` lists. The walk stops where it is and a model call in flight
— the question's embedding or the LLM rerank — is interrupted; the question then answers `200` with
`"status": "cancelled"`, `"cancelled": true` and no context, by the same rule: once this route has
answered `"cancelled": true`, the question is not answered.

---

## Monitoring & Operations

### Health check

**Request**

```bash
curl http://localhost:8080/health
```

**Response — always `200 OK` while the process is alive**

```json
{
  "live": true,
  "ready": true,
  "healthy": true,
  "epoch": 1234,
  "coverage": 1.0000,
  "latencyMs": 5,
  "indexerRunning": true
}
```

**Response during cold start** (ready/healthy still false, but still `200 OK`)

```json
{
  "live": true,
  "ready": false,
  "healthy": false,
  "epoch": 0,
  "coverage": 0.0000,
  "latencyMs": 2,
  "indexerRunning": true
}
```

- `live: true` as long as the process is running — use for liveness probes. The endpoint always returns HTTP 200 if the process is alive, so liveness probes should check this field rather than the status code.
- `ready` flips to `true` when `coverage ≥ excalibur.health.readiness-threshold` (default `0.5`) — use for readiness probes (load balancers / K8s readiness).
- `healthy` flips to `true` when `coverage ≥ excalibur.health.healthy-threshold` (default `0.9`) — the higher bar of the two.
- `epoch` — current visibility epoch (monotonically increasing).
- `coverage` — the share of this node's live segments that are in a state a query reads, in `[0.0, 1.0]`. Live means everything the catalog holds and has not retired, so a segment compaction folded into its successor is not counted as corpus this node is missing. **This is not a warm-up gauge.** A segment still absorbing its write log is searched, so it counts, and an empty segment counts as readily as a full one — on a node whose segments are all accounted for this reads `1.0000` from the first moment it starts. It falls when a segment is stranded in a state no query reads, and reads `0.0000` before the first segment exists, which is the cold start above. For how much of the corpus a *particular answer* came from, read `coverage.estimated_corpus_coverage` in the query response; for ingestion progress, read `entries.total` and `segments.active` from `/v1/stats`.
- `latencyMs` — time taken to compute the health response. Exceeding `excalibur.health.max-latency-ms` (default `5000`) sets `healthy` to `false` by itself, whatever the coverage. `ready` is left on coverage alone: a probe that waited that long has already timed out, and a slow answer here is not a reason to stop serving traffic.
- `indexerRunning` — whether the worker that drains the HNSW integration queue is alive. A node started by the application always carries it; it is left out only where the endpoint is embedded without an index orchestrator to ask. Reported beside the verdict rather than folded into it, because `live`, `ready` and `healthy` mean what they are documented to mean above and clients already parse them. If this is `false` the node is indexing nothing while everything else here still reads healthy; `/health/ready` is the route that turns that into a status code.

### Readiness check

`/health` answers `200` whatever it finds, so a `httpGet` probe pointed at it can only ever
conclude that the process is alive. `/health/ready` answers the other question, with a status code
an unmodified Kubernetes probe or load balancer health check acts on.

**Request**

```bash
curl -i http://localhost:8080/health/ready
```

**Response — `200 OK` when this node can serve**

```json
{
  "ready": true,
  "failed": [],
  "draining": false,
  "coverage": 1.0000,
  "indexerRunning": true,
  "diskAvailableRatio": 0.4200
}
```

**Response — `503 Service Unavailable` when it cannot**

```json
{
  "ready": false,
  "failed": ["drained", "disk"],
  "draining": true,
  "coverage": 1.0000,
  "indexerRunning": true,
  "diskAvailableRatio": 0.0100
}
```

`failed` names every check that did not pass, so the `503` says what to do about itself:

| Check | Fails when | What it catches that nothing else does |
|---|---|---|
| `drained` | `POST /v1/drain` was called | An operator taking the node out of rotation before a restart |
| `indexer` | the index orchestrator is not running | A dead integration worker: the queue grows while coverage stays `1.0000` |
| `disk` | free volume space is below `excalibur.health.min-free-disk-ratio` (default `0.05`) | A node that can no longer write the replacement segment a compaction or a rolling reindex produces |
| `coverage` | `coverage < excalibur.health.readiness-threshold` | Segments stranded in a state no query reads |
| `unreadable` | this node's own state could not be read at all | A node too broken to answer the question, reported as `503` rather than `500` — a probe reads a `500` from a readiness route as "the probe is broken" and keeps sending traffic. It is the only label that appears alone, without the measurements beside it |

Use it as the readiness probe and `/health` as the liveness probe:

```yaml
livenessProbe:
  httpGet: { path: /health, port: 8080 }
readinessProbe:
  httpGet: { path: /health/ready, port: 8080 }
```

A node with no corpus yet reports `503` with `coverage` in `failed`. That is the same verdict
`/health`'s `ready` field gives, carried in the status code: a node holding nothing
a query can read should not be receiving query traffic.

The free-disk floor is `excalibur.health.min-free-disk-ratio`, 5% by default. It is not a "disk is
filling up" warning — `volumes` on `/v1/stats` is that — it is the point past which a rewrite can no
longer be relied on to complete, so size it against the largest segment a compaction will rewrite:
volumes that need more headroom than that raise it, and a deployment whose volumes sit deliberately
full lowers it rather than living with a node that reports itself out of rotation while working.

### Drain

Tell a load balancer to stop choosing this node, without stopping the node. Do this before a
rolling restart or a manual compaction; without it the in-flight requests at the moment of
shutdown are dropped.

```bash
# Take it out of rotation
curl -X POST -H "Authorization: Bearer $EXCALIBUR_API_AUTH_TOKEN" \
  'http://localhost:8080/v1/drain?reason=rolling%20restart'
# {"draining": true, "sinceMs": 1736899200000, "reason": "rolling restart"}

# ... wait for in-flight work to finish, then restart ...

# Put it back
curl -X DELETE -H "Authorization: Bearer $EXCALIBUR_API_AUTH_TOKEN" \
  http://localhost:8080/v1/drain
# {"draining": false}
```

A drained node keeps serving every request it is sent. Only `/health/ready` changes, because the
traffic still arriving during a drain is the traffic that has not noticed yet, and refusing it
would cause the outage the drain exists to avoid. Both verbs are idempotent, and the flag is not
persisted: a restart clears it. A `reason` over 256 characters is refused with `400` and
`"code": "invalid_request"`, and the node stays as it was.

### Version

```bash
curl -H "Authorization: Bearer $EXCALIBUR_API_AUTH_TOKEN" http://localhost:8080/v1/version
```

```json
{
  "name": "ExcaliburDB",
  "version": "1.0.0-SNAPSHOT",
  "jvm": "21.0.5",
  "startedAtMs": 1736899200000,
  "uptimeMs": 43200000
}
```

`version` reads `Implementation-Version` from the jar manifest, so it is `unknown` when the node
was launched from a directory of class files rather than from the packaged jar. The same line is
printed at startup.

### Queries in flight

```bash
curl -H "Authorization: Bearer $EXCALIBUR_API_AUTH_TOKEN" \
  http://localhost:8080/v1/query/status
```

```json
{
  "active": 2,
  "registered": 1841,
  "cancelled": 3,
  "queries": [
    {"query_id": "1f0c...", "correlation_id": "9c41e07a",
     "started_at_ms": 1736899200000, "duration_ms": 91400, "cancelled": false,
     "kind": "corpus"}
  ]
}
```

`kind` is `corpus` for a `POST /v1/query` search and `graph` for a `POST /v1/graph/query`
question. Both are listed, counted and cancelled alike.

Longest-running first, so the query that will not finish is the first line. Its `query_id` is what
`DELETE /v1/query/{query_id}` takes, which makes this the way to learn the id of a query you did not
issue yourself. At most 100 queries are listed; `truncated` counts the rest.

`correlation_id` is generated by the server for each query — eight hexadecimal characters, not
something a client supplies — and is the `correlationId` the node's log lines for that query carry,
and the `X-Correlation-ID` header on the query's request to the embedding endpoint. It is how a slow query listed here is found in the log.

### Stats

**Request**

```bash
curl http://localhost:8080/v1/stats
```

**Response — `200 OK`**

```json
{
  "segments": {
    "total": 1024, "active": 980, "indexing": 40,
    "warming": 2, "compacting": 0, "tombstoned": 2, "purged": 0
  },
  "entries": {"total": 15000000},
  "volumes": {"count": 1, "totalBytes": 5368709120, "usedBytes": 3221225472,
              "availableBytes": 2147483648},
  "hnsw": {"queueDepth": 50000, "queueDepthLimit": 100000, "vectorsIntegrated": 14000000},
  "visibility": {"epoch": 42, "registeredSegments": 1024, "visibleSegments": 1024},
  "coverage": 1.0000,
  "workers": {"indexOrchestratorRunning": true},
  "vectorIndex": {"segmentsWithoutIndex": 0},
  "breakers": {"embedding": "CLOSED", "llmRelevancy": "CLOSED",
               "queryExpansion": "CLOSED", "graphExtraction": "CLOSED",
               "graphRerank": "CLOSED", "graphQueryEmbedding": "CLOSED",
               "graphBuildEmbedding": "CLOSED"},
  "lexical": {
    "engine": "native", "indexed": 15000000, "segments": 12,
    "liveChunks": 14980000, "erasedChunks": 20000, "erasedRatio": 0.0013,
    "erasureRequests": 3, "oldestErasureAgeMs": 412000, "compactionDue": false,
    "unreadableChunksDropped": 0, "unsearchableChunks": 0, "unreadableSegments": 0,
    "outdatedSegments": 0
  },
  "graph": {
    "namespaces": {"open": 3, "maxOpen": 16, "evictions": 41},
    "budget": {"graphMappings": 81, "processMappings": 12408, "mappingHighWater": 45871,
               "mappingLimit": 65530, "limitRead": true, "graphDescriptors": 0,
               "processDescriptors": 412, "descriptorHighWater": 734003, "descriptorLimit": 1048576},
    "builds": {"running": false, "completed": 12, "failed": 0, "cancelled": 1},
    "automaticBuilds": {"enabled": true, "running": 0, "completed": 184, "unchanged": 3,
                        "failed": 0, "cancelled": 0, "superseded": 2},
    "erasure": {"namespacesOwing": 1, "outstanding": 2, "overdueNamespaces": 0,
                "unreadableNamespaces": 0, "oldestAgeMs": 91000},
    "ingest": {"documentsSeen": 20412, "factsStaged": 131877, "unresolvedDocuments": 0,
               "extractionFailures": 3, "tenantFailures": 0, "sinkRefusals": 0,
               "withdrawalFailures": 0}
  },
  "queryCache": {
    "hits": 8412, "misses": 2190, "evictions": 0, "invalidations": 1877,
    "size": 1024, "capacity": 1024, "hitRatio": 0.7934
  }
}
```

`purged` is always `0`: reclaiming a segment deletes its catalog row rather than keeping a
tombstone of one, so a retired segment is counted under `tombstoned` until it is reclaimed and
then counted nowhere. `coverage` is the same number `/health` reports — see above for what it
does and does not measure.

`volumes.count` is one on a node that keeps everything in its data directory, which is the
default. It rises with `excalibur.shard.volumes`, and `totalBytes`/`usedBytes` are then the sum
across all of them — so a node running short of room shows it here before a write fails.

Watch `hnsw.queueDepth` — if it grows without bound, the integration worker can't keep up with ingestion (check logs for errors).

The three blocks after `coverage` are the states this node keeps serving through, and none of them
shows up anywhere else:

- `workers.indexOrchestratorRunning` — `false` means the HNSW integration worker is dead. Nothing
  is being integrated, `hnsw.queueDepth` grows without bound, and `coverage` and `/health` both
  stay exactly as they were.
- `vectorIndex.segmentsWithoutIndex` — segments that came up without their vector index. Zero is
  the only healthy value. Such a segment stays in service with its key-value data intact, so a
  vector search over it is neither an error nor empty: it is *short*, by whatever that segment
  held. When it is non-zero, `reasons` names each segment and why (at most 32 of them, then
  `truncated`), because a dimension mismatch and an unreadable file need different answers.
- `breakers` — one entry per circuit breaker this node has, each `CLOSED`, `HALF_OPEN` or `OPEN`,
  and each omitted where there is no such component rather than reported as healthy. Each
  breaker guards a different call, and any one can be open while the others are closed.
  `breakers.embedding`: when it is open the node has stopped calling its embedding provider and
  retrieval has silently fallen back to lexical-only. `breakers.llmRelevancy`: when it is open
  LLM re-ranking is bypassed on every route and the answer keeps the ranking it already had.
  `breakers.queryExpansion`: when it is open every query is searched as typed, without the
  formulations the chat model adds to widen the lexical half's recall. `breakers.graphExtraction`:
  when it is open documents are still ingested and indexed, but none of them adds a fact to the
  graph. `breakers.graphRerank`: when it is open `POST /v1/graph/query` stops asking the chat
  model to rerank its candidates and answers in the order BM25 - or, for a graph built with
  entity vectors, the exact vector rerank - gave them. `breakers.graphQueryEmbedding`: when it is
  open a graph question carries no embedding, so that exact vector rerank is skipped.
  `breakers.graphBuildEmbedding`: when it is open a graph build still publishes, but the entities
  it could not embed carry no vector, so questions about them skip the vector rerank until a later
  build embeds them. It is a separate breaker from `graphQueryEmbedding` though both call the same
  endpoint and model, because they stop different things: a build's bulk batches failing must not
  take the vector rerank away from every query, nor a burst of failed questions strip the vectors
  from a build. The three graph breakers are one each for the node, not one per namespace - every
  namespace's graph calls the same endpoint through the same client - and each appears once it is
  first needed: `graphRerank` with the first graph on a node whose chat endpoint is in use,
  `graphQueryEmbedding` with the first graph built with entity vectors, and `graphBuildEmbedding`
  with the first build that embeds an entity (never, with `excalibur.graph.entity-vectors-enabled`
  off). All seven leave the node
  answering `200` with nothing in the response saying so, which is the whole reason they are
  reported here. On `/metrics` each appears as
  `excalibur_circuit_breaker_state` under a `breaker` label, so one alert on `> 0` covers each new
  breaker without being rewritten.

`queryCache` appears only on a node with `excalibur.query.cache.enabled=true`. Read `evictions`
and `invalidations` separately rather than together: an eviction is the cache being too small for
the traffic, which a larger `excalibur.query.cache.max-entries` fixes, and an invalidation is the
corpus having moved under an entry, which no size would have helped. A node with a low
`hitRatio` and near-zero `evictions` is not under-sized — it is being written to faster than the
same question comes back, and the cache is not the right tool for it.

The `lexical` block is present only when this node keeps a chunk index; an absent block and an index
reporting zeroes are different states. Within it:

- `engine` is which implementation is answering, `native` or `lucene`. `segments` is how many the index holds, which is what a query has to visit — compaction is what keeps it bounded.
- `indexed` counts the chunks handed to this index since the process opened it, which is what to watch during an ingestion run. It is not the size of the corpus: a node restarted over a populated store reports `0` here and a non-zero `liveChunks` until something ingests again.
- `liveChunks` is what a query can match. `erasedChunks` is hidden from queries but still on disk — erased chunks and replaced versions of re-crawled ones both count here, and a compaction is what removes them.
- `unsearchableChunks` is on disk and matched by no query, because the segment holding it could not be opened: a column failed its checksum or its files are missing. `unreadableSegments` counts those segments, and `unreadable` — present only when there is one, capped at 32 entries with `unreadableTruncated: true` past that — names each: `segment`, its `chunks`, whether it is `rebuildable`, and the `reason`. A rebuildable segment is rebuilt by the next compaction from its key table and the chunk text in storage, and the node asks for that compaction itself; one that is not rebuildable needs its documents reindexed. Neither makes the node unready — it keeps answering from the other segments. A segment that is not rebuildable is kept only while no erasure is owed: its names are the only record of what it holds, so no erasure can be shown to have reached it, and recording one — or starting with one owed — removes it, logs it at `ERROR` and counts its chunks in `unreadableChunksDropped`. Copy it aside first, with `excalibur-fsck --repair` and the node stopped, if you want to keep it.
- `outdatedSegments` counts segments written in an older format. They answer exactly, but carry no checksums, so damage to them cannot be detected. Compaction upgrades them a few at a time on its own.
- `erasureRequests` and `oldestErasureAgeMs` are the erasure backlog: what was promised and not yet discharged, and how long the oldest has waited. Compare the age against `excalibur.ingest.lexical-max-latency-seconds`. Nothing else in this response would show that deadline going unmet.
- `compactionDue` is whether the index would compact if asked right now — because its policy says so, or because a segment is waiting to be rebuilt or upgraded. Compaction runs at the end of an ingestion or reindex run, and on the sweep that enforces `excalibur.ingest.lexical-max-latency-seconds`, so a node reporting `true` settles within a tenth of that bound even when nothing ingests.
- `unreadableChunksDropped` counts chunks a native-index compaction dropped because their stored text failed its checksum or could not be decoded — damage no retry repairs, and waiting on it would keep every erasure owed in those segments on disk — and the chunks of any segment removed because an erasure was owed while neither its postings nor its key table could be read. Each one stops matching keyword queries while still being served by vector search. Above zero means a storage segment is damaged: check the disk, and reindex the affected documents from their source. It stays `0` on the Lucene engine, which keeps its own copy of the text.
- Both engines answer these the same way. Lucene's own merges reclaim deleted documents on a schedule of their own, which never fires for one erased chunk in a large index, so the Lucene engine records the same durable obligation the native one does and is held to the same `excalibur.ingest.lexical-max-latency-seconds`. What differs is only what a compaction rewrites: the native engine rewrites the segments it selected, Lucene force-merges every segment holding a deletion.

The `graph` block is present only on a node that serves a graph. Every figure in it is a total
across namespaces, never a row per namespace — which namespace owes what is
`GET /v1/graph/namespaces`'s job. Within it:

- `namespaces.evictions` climbing steadily means the working set does not fit `excalibur.graph.max-open-namespaces` or the mapping budget, and every eviction is a reopen some request pays for.
- `budget` sets two shares against each limit. `graphMappings` and `graphDescriptors` are what eviction can give back; `processMappings` and `processDescriptors` are the whole process — segments, vector graphs, the chunk index and the JVM itself — which is what the kernel limit is measured against. Graph eviction starts when the whole process crosses `mappingHighWater`. A process figure is `null` where the platform cannot be asked, and `descriptorLimit` is `0` where no descriptor limit is enforced.
- `builds` counts builds asked for through `POST /v1/graph/build` since startup, by how they ended. A cancelled build is one somebody asked to stop, not a failure.
- `automaticBuilds` counts the builds the node started by itself to keep each graph up with its staging: `running` now (several can run, up to `excalibur.graph.auto-build-max-concurrent`), then `completed`, `unchanged` (the graph was already current once the build held its lock), `failed`, `cancelled` (stopped by `DELETE /v1/graph/build` or by shutdown) and `superseded` — an erasure recorded while the build ran refused its publish, and the next build leaves it out. Superseded is not a failure; a steadily rising count means a namespace is being erased faster than it can be built. `enabled` is `false` when `excalibur.graph.auto-build-enabled` is off, so a node that never builds by itself is not mistaken for one with nothing to build. A rising `failed` here is a graph falling behind with nobody asking for it.
- `erasure` is the graph's erasure backlog across every namespace on disk, resident or not. Compare `oldestAgeMs` against `excalibur.graph.erasure-max-latency-seconds`; `overdueNamespaces` is how many have already missed it. `unreadableNamespaces` are namespaces whose log could not be read, and so are in none of the other figures. `oldestAgeMs` is `null` when nothing is owed. The block is absent when the graph root cannot be listed, which is not the same as owing nothing.
- `ingest` is present only where ingestion stages facts into the graph (a chat model is configured). `unresolvedDocuments`, `extractionFailures` and `tenantFailures` count documents the graph did not take: no registered source named their namespace, the extractor failed on them, or their namespace would not open — or no longer exists and the node would not recreate it, having been dropped on a node that requires explicit creation or has reached `excalibur.graph.max-namespaces`. A published one among them is searchable and its facts are missing, and it is not offered to the graph again unless it changes; nothing else shows that. A replaced or removed one whose namespace would not open still owes the withdrawal of what was staged from it: that is handed to the namespace when it next opens, which the erasure sweep keeps trying, and only a restart before then loses it — the log says so at `ERROR`, naming the document.
- `sinkRefusals` counts reports the graph sink threw on instead of counting under one of those reasons. It should stay `0`: the sink is required to absorb its own failures, and one that throws has left a published document's facts missing, or a removed document's staged facts neither withdrawn nor owed. The log names each document.
- `withdrawalFailures` counts the times a replaced or removed document's staged facts could not be withdrawn when it was reported. None of them is dropped. Each is recorded in the namespace's `graph-staging/withdrawals.log` and retried until it is made: when the namespace next opens, on the erasure sweep over the namespaces that are resident, before every build, and whenever the document is reported again. Nothing newer is staged for that document until then, because the retry withdraws by document and would take a newer version's facts with the old ones. A build tries the withdrawal first and, if it is still refused, publishes what the document used to say, so a figure that keeps climbing means the staging logs are refusing to be rewritten; the log names each document.

### Reclaim space now

Erasing a document, replacing it on a re-crawl and splitting a segment all leave tombstones
behind: entries that no query can match and every byte of which is still on disk. Background
sweeps reclaim them on a timer — `excalibur.shard.compaction-interval-ms` for segment files,
`excalibur.shard.hnsw-compaction-interval-ms` for vector graphs, and a sweep every tenth of
`excalibur.ingest.lexical-max-latency-seconds` for the lexical chunk index — which is the right
default and the wrong answer when the space is needed before the next sweep. One request
compacts all three.

```bash
curl -X POST http://localhost:8080/v1/compact \
  -H 'Content-Type: application/json' \
  -d '{"force": false}'
```

```json
{"state": "running", "force": false, "started_at_ms": 1736899200000}
```

The reply is `202`: compaction on a large corpus is minutes of I/O, far longer than a request
should be held open, so the run happens behind the response. A second request while one is
running is answered `409` rather than queued.

`force` is optional and defaults to `false`, which applies exactly the thresholds the background
sweeps apply — `excalibur.shard.compaction-tombstone-ratio` and
`excalibur.shard.hnsw-compaction-tombstone-ratio`, and for the chunk index
`excalibur.ingest.lexical-tombstone-ratio`, `lexical-max-latency-seconds` and
`lexical-max-segments` — and so brings forward work that would have happened anyway.
`{"force": true}` rewrites every live segment and rebuilds every graph whether or not there is
anything dead in them, and rewrites every live segment of the chunk index, dropping any chunk the
store no longer holds (under `lexical-engine=lucene`, every deletion Lucene is holding is
expunged). That is what to send after erasing a large fraction of the corpus, and otherwise a
great deal of I/O for nothing.

Queries and ingestion continue throughout. A segment is rewritten beside its original and swapped
in at the end, under the same lock the background worker takes, so a manual run and a scheduled
one can never rewrite the same segment twice.

The body may be empty. Otherwise it must be one well-formed JSON object whose only member is
`force`: a body that is not, a misspelled or unknown member, or a `force` that is not a boolean
is a `400` `invalid_request` and nothing runs — each would otherwise read as "no `force`" and
start the light run. A body over the request size limit is a `413`, and any method but `POST` or
`DELETE` a `405`.

### Stop a compaction

A forced run rewrites every live segment, rebuilds every graph and rewrites the chunk index, which
on a large corpus is minutes of saturated I/O. One started at the wrong time is stopped here rather than by stopping the
process.

```bash
curl -X DELETE http://localhost:8080/v1/compact \
  -H "Authorization: Bearer $EXCALIBUR_API_AUTH_TOKEN"
```

**Response — `200 OK`**

```json
{"cancelled": true, "message": "Compaction was asked to stop; poll /v1/compact/status for when it has"}
```

`"cancelled": false`, with `"message": "No compaction is running"`, means there was no run in
progress — an answer rather than an error, since the state you asked for is the state you have.
It is charged against the mutate budget like starting one.

The run is *asked* to stop and ends at its next segment boundary, keeping what it had already
reclaimed. That is safe at any point: a rewrite builds its replacement beside the original and
swaps it in only at the end, so what a stopped run loses is its own unfinished work, never data.
The chunk index is rewritten as one replacement rather than segment by segment, so a stop during
its rewrite keeps none of that rewrite: what it had built is discarded and the index is left
exactly as it was. `GET /v1/compact/status` reads `cancelled` once it has ended. Only a run started with
`POST /v1/compact` is stopped; the background sweeps carry on as configured.

### Compaction status

`POST /v1/compact` answers before the work is done, so this is how the run's verdict is read back.

```bash
curl http://localhost:8080/v1/compact/status
```

```json
{
  "state": "completed",
  "force": false,
  "started_at_ms": 1736899200000,
  "finished_at_ms": 1736899213820,
  "duration_ms": 13820,
  "segments_considered": 64,
  "segments_compacted": 9,
  "segments_failed": 0,
  "segments_skipped": 55,
  "graphs_considered": 64,
  "graphs_compacted": 4,
  "graphs_skipped": 60,
  "graphs_failed": 0,
  "lexical": {
    "performed": false,
    "segments_rewritten": 0,
    "segments_produced": 0,
    "chunks_removed": 0,
    "groups_abandoned": 0,
    "segments_rebuilt": 0,
    "segments_upgraded": 0,
    "reason": "not due: 12 of 7200 document(s) tombstoned across 4 segment(s)"
  }
}
```

- **`state`** — `idle` before the first run since startup, `running` while one is happening,
  `completed` once it finished, `cancelled` when `DELETE /v1/compact` stopped it — with the counts
  of what it did before it stopped — and `failed` when the run itself raised an error, in which
  case `error` carries the reason and there are no counts.
- **`graphs_compacted`** counts only graphs where space actually came back. Forcing a run skips
  the tombstone-ratio policy, not the check for whether there is anything to reclaim, so a forced
  run over a corpus with few deletions reports most of its graphs under **`graphs_skipped`** —
  which is the honest answer, not a sign the force was ignored.
- **`segments_considered`** is every live segment the run looked at; **`segments_skipped`** is
  those it left alone, because the policy declined them or the background worker was already
  rewriting them. Neither is a fault.
- **`segments_failed`** is the honest middle: those segments still hold their dead weight, the
  reason for each is in the node's log, and the run is still reported as `completed` because the
  rest of it succeeded. A run is not all-or-nothing and is not reported as though it were.
- The `graphs_*` counts say the same for the HNSW graphs, which reclaim deleted nodes by
  renumbering rather than by rewriting a log.
- **`lexical`** is the chunk index's half, present only on a node that keeps one. It is compacted
  after the segment store and reported whatever the store's half came to, so `state` and `error`
  describe the store alone. `performed: false` with a `reason` is the index's policy finding
  nothing due, as above, or a run stopped before it reached the index or during its rewrite; with an `error` instead of
  counts, the index's compaction failed. **`segments_rewritten`** and **`segments_produced`** are
  lexical segments in and out, and **`chunks_removed`** is the tombstoned chunks — and chunks the
  store no longer holds — that did not survive the rewrite. **`groups_abandoned`** is groups of
  segments the rewrite left untouched because a surviving chunk's text could not be read back from
  storage just then; they keep their dead weight, and any erasure owed in them stays owed for the
  next compaction. When every group was abandoned nothing was published: `performed` is `false`
  and the `reason` begins `nothing published:`. When only some were, `performed` is `true` and the
  `reason` begins `partial:`. A `DELETE /v1/compact` arriving while
  the index is being rewritten ends the rewrite at its next checkpoint — the next group of
  segments or the next chunk — rather than interrupt I/O the index's queries share. What it had
  built is discarded and nothing is published, so the index is exactly as it was: the run reads
  `cancelled` and `lexical` reads `performed: false` with a `reason` beginning `stopped:`.
  **`segments_rebuilt`** and **`segments_upgraded`** are the rewritten segments
  chosen for what they were: damaged ones, searchable again, and ones in an older format, now in
  the current one. Every compaction takes these on whatever the policy says — every rebuildable
  damaged segment, and up to the merge fan-in of older-format ones, oldest first; a forced run
  upgrades all of them.

Only the most recent run is kept; the next one replaces it.

### Stop a graph build

A graph build replays every staged fact, indexes the prose behind them and embeds every entity —
minutes of saturated I/O and embedding calls on a large corpus. `DELETE /v1/graph/build` stops the
build in progress for the namespace `X-Excalibur-Namespace` names, whether `POST /v1/graph/build`
started it or the node did by itself (see [Keeping the graph current](README.md#keeping-the-graph-current)).

```bash
curl -X DELETE http://localhost:8080/v1/graph/build \
  -H "Authorization: Bearer $EXCALIBUR_API_AUTH_TOKEN" \
  -H "X-Excalibur-Namespace: acme"
```

**Response — `200 OK`**

```json
{"cancelled": true, "explicit": false, "automatic": true,
 "message": "The graph build was asked to stop; poll /v1/graph/build/status for when it has. Nothing it had assembled is published. The staged changes stay staged and are built automatically no sooner than 900s after it stops, or at once by POST /v1/graph/build."}
```

| Field | Meaning |
|-------|---------|
| `cancelled` | Whether any build of the namespace was asked to stop — `explicit` or `automatic` |
| `explicit` | Whether a build started by `POST /v1/graph/build` was asked to stop |
| `automatic` | Whether a build the node started by itself was asked to stop |
| `message` | What happens next, or that no build of the namespace was running |

`"cancelled": false` means no build of that namespace was running — an answer rather than an
error, and one given even while another namespace builds, since a caller holding one tenant's
header cannot stop another tenant's build. It is charged against the mutate budget like starting
one.

The build is *asked* to stop and ends at its next staged fact, snippet or embedded entity. It
publishes nothing: a build assembles beside the served graph and replaces it in one rename, so the
namespace goes on serving the graph it had. The readback is `GET /v1/graph/build/status`: an
explicit build reads `"state": "cancelled"` once it has stopped; an automatic one reads, in the
`automatic` block, `"last_result": "cancelled"` and `"state": "deferred"` with
`next_attempt_at_ms`. A stopped automatic build is not restarted on the next pass, and its changes
are not dropped: they stay staged, the graph stays `behind_staging`, and the node builds them
automatically once `excalibur.graph.auto-build-max-delay-seconds` has passed since the stop —
sooner if `POST /v1/graph/build` asks. A stop is not a failure: it neither adds to
`consecutive_failures` nor resets it, and a second stop defers by the same amount rather than
doubling.

### Audit log

Every request that changes what the node holds or how it behaves leaves exactly one event on the
`excalibur.audit` logger — whether it succeeded, was refused, was unauthenticated or was rate
limited, because the guard runs inside the audit and not before it. Reads are not audited.

```json
{"timestamp": "2026-09-23T22:17:29.114-0300", "logger": "excalibur.audit", "level": "INFO",
 "message": "audit erasure.documents accepted status=202 request_id=op-42 client=203.0.113.7 targets={...}",
 "audit_action": "erasure.documents", "audit_outcome": "accepted", "http_status": 202,
 "request_id": "op-42", "client_address": "203.0.113.7",
 "http_method": "POST", "http_path": "/v1/erasure",
 "audit_targets": {"source_id": "project-docs", "scope": "document", "documents_named": 1,
                   "request_id": "0b7e1f7a-3c1d-4e59-9a4f-2a6f1d0c9e11"}}
```

| Action | Route |
|---|---|
| `source.register`, `source.update`, `source.deregister` | `POST`, `PUT`, `DELETE /v1/ingest` |
| `ingest.cancel` | `DELETE /v1/ingest/run` |
| `documents.supply` | `POST /v1/documents` |
| `reindex.start`, `reindex.cancel` | `POST`, `DELETE /v1/reindex` |
| `erasure.documents` | `POST /v1/erasure` |
| `erasure.graph` | `POST /v1/graph/erasure` |
| `compaction.start`, `compaction.cancel` | `POST`, `DELETE /v1/compact` |
| `graph.build.start`, `graph.build.cancel` | `POST`, `DELETE /v1/graph/build` |
| `graph.facts.assert`, `graph.facts.retract` | `POST /v1/graph/facts`; `DELETE /v1/graph/facts` and `DELETE /v1/graph/facts/{fact_id}` |
| `graph.namespace.create`, `graph.namespace.delete` | `PUT`, `DELETE /v1/graph/namespaces/{namespace}` |
| `query.cancel` | `DELETE /v1/query/{query_id}` |
| `node.drain`, `node.undrain` | `POST`, `DELETE /v1/drain` |

`audit_outcome` is `success`, `accepted` (a `202`: recorded, finishing in the background),
`rejected` (other `4xx`), `unauthenticated` (`401`), `rate_limited` (`429`), `failed` (`5xx`) or
`error` (the handler threw before answering). `request_id` is the caller's `X-Request-Id` when it
is 1–128 characters of `[A-Za-z0-9._:-]`, otherwise one the node generates; either way it comes
back in the `X-Request-Id` response header, so a caller can quote it. `client_address` is resolved
as rate limiting resolves it: the peer, or the `X-Forwarded-For` hop `excalibur.api.trusted-proxies`
vouches for. The event's timestamp is when the request finished.

`audit_targets` names identifiers and counts, never content. A graph erasure asked by name records
`"entity_by": "name"` and the `request_id` it was given, not the name; a document erasure records
its source and `documents_named`, not which documents; a fact retraction records
`"retract_by": "fact_id"` or `"triple"` and the `fact_ids` and `request_ids` it resolved to, never
the subject, relation or object. An audit trail is kept longer and read more
widely than the data it describes, and copying an erased name into it would undo the erasure it
records.

The logger is pinned at `INFO` in the shipped `logback.xml`, so `EXCALIBUR_LOG_LEVEL=WARN` quiets
the node without silencing its audit trail, and its events go to the same JSON stream as the rest.
To keep them apart — a separate file, a separate retention, a separate shipper — copy the shipped
`logback.xml`, give the logger its own appender with `additivity="false"`, and start the node with
`-Dlogback.configurationFile` pointing at the copy:

```xml
<appender name="AUDIT_FILE" class="ch.qos.logback.core.rolling.RollingFileAppender">
    <file>/var/log/excalibur/audit.json</file>
    <rollingPolicy class="ch.qos.logback.core.rolling.TimeBasedRollingPolicy">
        <fileNamePattern>/var/log/excalibur/audit.%d{yyyy-MM-dd}.json</fileNamePattern>
        <maxHistory>365</maxHistory>
    </rollingPolicy>
    <encoder class="net.logstash.logback.encoder.LogstashEncoder"/>
</appender>
<logger name="excalibur.audit" level="INFO" additivity="false">
    <appender-ref ref="AUDIT_FILE"/>
</logger>
```

### Metrics


`GET /metrics` serves the Prometheus text exposition format. A scrape config needs the bearer
token, which every scraper supports:

```yaml
scrape_configs:
  - job_name: excaliburdb
    authorization:
      credentials_file: /etc/prometheus/excalibur-token
    static_configs:
      - targets: ['excalibur:8080']
```

```bash
curl -H "Authorization: Bearer $EXCALIBUR_API_AUTH_TOKEN" http://localhost:8080/metrics
```

Everything exported is a figure the node already measures; nothing here is estimated or derived.

| Family | Type | What it answers |
|---|---|---|
| `excalibur_query_latency_milliseconds{quantile=...}` | summary | p50, p90, p95, p99, p99.9 and `_count`. No `_sum`: the histogram reconstructs its mean from bucket positions, and an estimate published as an exact total is worse than an absent one |
| `excalibur_http_responses_total{class="1xx".."5xx"}` | counter | Request rate and error rate. Counted where every response body is written, so a route added later is instrumented by existing |
| `excalibur_http_rejections_total{reason="throttled"\|"unauthenticated"}` | counter | Rate-limit and capacity refusals, and authentication failures, counted rather than left to the log |
| `excalibur_queries_executed_total`, `excalibur_entries_ingested_total`, `excalibur_ingestion_rate_entries_per_second` | counter, gauge | Query and ingestion throughput |
| `excalibur_queries_active`, `_registered_total`, `_cancelled_total` | gauge, counter | What is running now; the same figures `/v1/query/status` serves |
| `excalibur_segments{state=...}`, `excalibur_segments_total`, `excalibur_entries_total` | gauge | The segment lifecycle and corpus size |
| `excalibur_coverage_ratio`, `excalibur_visibility_epoch`, `excalibur_visible_segments` | gauge | Visibility |
| `excalibur_hnsw_queue_depth`, `_limit`, `excalibur_hnsw_vectors_integrated_total` | gauge, counter | Vector integration backlog |
| `excalibur_volume_bytes_total`, `_used`, `_available`, `excalibur_volume_count` | gauge | Disk |
| `excalibur_index_orchestrator_running`, `excalibur_segments_without_vector_index`, `excalibur_circuit_breaker_state{breaker="embedding"\|"llm_relevancy"\|"query_expansion"\|"graph_extraction"\|"graph_rerank"\|"graph_query_embedding"\|"graph_build_embedding"}` | gauge | The three partial failures described under Stats. Each breaker is `0` closed, `1` half-open, `2` open, so `> 0` is "this node is not using that part of its provider". A label is present only where the node has that component: `query_expansion` with a chat model behind query expansion, `graph_extraction` with a chat model behind relation extraction, `graph_rerank` once a graph that reranks with the chat model has been opened, `graph_query_embedding` once a graph built with entity vectors has, `graph_build_embedding` once a graph build has embedded an entity. The graph three carry no namespace label - every namespace shares them - so the series count stays at seven however many tenants the node serves |
| `excalibur_lexical_*` | gauge, but for the `_total` counter below | Chunk index size and the erasure backlog, including `_oldest_erasure_age_seconds` |
| `excalibur_lexical_chunks{state="live"\|"erased"\|"unsearchable"}` | gauge | Chunks by state; the three sum to everything the index holds. `unsearchable` is held in a segment that could not be opened and matched by no query |
| `excalibur_lexical_unreadable_segments`, `excalibur_lexical_outdated_segments` | gauge | Lexical segments that could not be opened, and segments in an older format awaiting rewrite. Above zero on the first is damage: alert on it |
| `excalibur_lexical_unreadable_chunks_dropped_total` | counter | Chunks the native index dropped because their stored text was corrupt, or because an owed erasure removed a lexical segment damaged beyond rebuilding. Any increase means damage on disk; alert on it |
| `excalibur_query_unnamed_results_dropped_total` | counter | Vector hits dropped from `/v1/query` answers because their graph node has no chunk identity. Any increase means a segment's node-to-chunk mapping is missing entries; alert on it |
| `excalibur_query_cache_lookups_total{result="hit"\|"miss"}`, `_evictions_total`, `_invalidations_total`, `excalibur_query_cache_entries`, `_capacity` | counter, gauge | Present only on a node with `excalibur.query.cache.enabled=true`. Hits and misses share one family so a hit ratio cannot be computed from a stale pairing. Evictions and invalidations are separate because they call for different actions: evictions mean the cache is too small for the traffic and `max-entries` is the answer, invalidations mean the corpus moved and no size would have helped |
| `excalibur_graph_namespaces_open`, `_open_limit`, `excalibur_graph_namespace_evictions_total` | gauge, counter | Graph tenants open, the open bound, and evictions |
| `excalibur_graph_build_running`, `excalibur_graph_builds_total{outcome="completed"\|"failed"\|"cancelled"}` | gauge, counter | Graph builds asked for through `POST /v1/graph/build` |
| `excalibur_graph_auto_build_enabled`, `excalibur_graph_auto_builds_running`, `excalibur_graph_auto_builds_total{outcome="completed"\|"unchanged"\|"failed"\|"cancelled"\|"superseded"}` | gauge, counter | Graph builds the node started by itself. A family of their own rather than a label on the one above, so existing queries on it keep their meaning. `_running` is a count, since several run at once. `superseded` is not a failure: an erasure arrived while the build ran and the next one leaves it out. Alert on `rate(excalibur_graph_auto_builds_total{outcome="failed"}[1h]) > 0` |
| `excalibur_mappings{scope="graphs"\|"process"}`, `_high_water`, `_limit`; `excalibur_descriptors{scope=...}`, `_high_water`, `_limit` | gauge | The tenant budget. `scope="process"` is omitted where it cannot be measured, and the descriptor mark and limit where no limit is enforced |
| `excalibur_graph_erasure_obligations`, `excalibur_graph_erasure_namespaces{state="owing"\|"overdue"\|"unreadable"}`, `excalibur_graph_erasure_oldest_age_seconds` | gauge | The graph erasure backlog, totalled across namespaces |
| `excalibur_graph_ingest_documents_total`, `_facts_staged_total`, `excalibur_graph_ingest_failures_total{reason="unresolved_source"\|"extraction"\|"namespace_unavailable"\|"sink_refused"}` | counter | Documents whose facts did not reach the graph |
| `excalibur_graph_ingest_withdrawal_failures_total` | counter | Withdrawals of a replaced or removed document's staged facts that failed and are retried |
| `excalibur_node_draining`, `excalibur_uptime_seconds`, `excalibur_build_info{version,jvm}` | gauge | Whether an operator has drained the node, how long it has been up, and which build it is |

Five alerts worth having, in ascending order of how quietly the condition fails:

```
rate(excalibur_http_responses_total{class="5xx"}[5m]) > 0.01 * rate(excalibur_http_responses_total[5m])
excalibur_index_orchestrator_running == 0
excalibur_mappings{scope="process"} / excalibur_mappings_limit > 0.9
excalibur_segments_without_vector_index > 0
excalibur_graph_erasure_namespaces{state=~"overdue|unreadable"} > 0
```

#### JMX

Six metric MBeans are published under the `com.eonmux.excalibur` domain, for a local VisualVM or
JConsole session attached to the process, beside `type=Logging`, which changes log levels (see
*Enabling debug logging*). The metric MBeans cover a subset of what `/metrics` serves, not all
of it:

| MBean | Attributes |
|---|---|
| `type=QueryLatency` | `count`, `p50`, `p90`, `p95`, `p99`, `p99.9`, `average`, `minimum`, `maximum`, `overflowCount` — milliseconds |
| `type=SystemHealth` | `health`, `isHealthy`, `ready`, `coverage` |
| `type=IngestionQueue` | `depth`, `percent`, `isUnderControl`, `isCritical`, `isFull` |
| `type=HnswQueueDepth` | `depth`, `percent`, `isUnderControl`, `isCritical`, `isFull`, and the tail-scan figures `averageTailScan`, `maxTailScan`, `totalTailScanned`, `totalVectorEntriesFound` |
| `type=VisibilityEpoch` | `epoch` |
| `type=IngestionThroughput` | `entriesIngested`, `queriesExecuted`, `ingestionRate`, `peakIngestionRate` |

Each MBean is also a notification emitter: subscribe to it (JConsole's *Notifications* tab, or
`addNotificationListener` from code) and it sends one notification each time the figure it
reports is recorded, carrying the value as its user data. No notification is sent while no listener is
subscribed.

| MBean | Notification type | Sent when | User data |
|---|---|---|---|
| `type=QueryLatency` | `excalibur.query.latency` | a query's response is assembled | that query's latency, ms (`Long`) |
| `type=SystemHealth` | `excalibur.system.health` | the health score is set | the score, 0.0–1.0 (`Double`) |
| `type=IngestionQueue` | `excalibur.ingest.queue` | the HNSW integration backlog is measured | the backlog depth (`Long`) |
| `type=HnswQueueDepth` | `excalibur.hnsw.queue` | the same measurement — the two beans report one queue | the backlog depth (`Long`) |
| `type=VisibilityEpoch` | `excalibur.visibility.epoch` | the visibility epoch advances | the new epoch (`Long`) |
| `type=IngestionThroughput` | `excalibur.ingest.throughput` | a document's chunks are published | total entries ingested (`Long`) |

Everything else in the table above is served by `/metrics` only: HTTP responses and rejections,
the active, registered and cancelled query counts, segments by state, corpus size, visible
segments, volumes, the index orchestrator, segments without a vector index, the circuit breakers,
the lexical index, the query cache, every graph family, the tenant budget, draining, uptime and
build info. JMX is **not** reachable from outside the
host unless the JVM was started with the flags below, and none of the packaged start scripts set
them — RMI's callback address does not survive a container's port mapping either. `/metrics` is
the supported remote route, and JMX is worth enabling for one thing `/metrics` cannot do: change
the log level on a running node (see *Enabling debug logging*).

```bash
JAVA_OPTS="-Dcom.sun.management.jmxremote \
  -Dcom.sun.management.jmxremote.port=9010 \
  -Dcom.sun.management.jmxremote.rmi.port=9010 \
  -Dcom.sun.management.jmxremote.local.only=true \
  -Dcom.sun.management.jmxremote.authenticate=false \
  -Dcom.sun.management.jmxremote.ssl=false" bin/excalibur-api
```

`local.only=true` with authentication off is the combination to ship: it is reachable over an SSH
tunnel or `kubectl port-forward` and not from the network. An unauthenticated JMX port that *is*
reachable is remote code execution, so if you open it, turn authentication and TLS on with it.

### Logs

Logback is pre-configured with JSON structured logging via logstash-encoder. Point your log shipper at stdout.

### Backups

Every byte of a node's state lives under its data directory — segments, write logs, the segment
catalog, the routing directory, the chunk index, the graph, the document registry, the source
catalog and the source status history. Nothing is kept anywhere else, so backing the node up is copying that one directory and
restoring it is putting the directory back.

`excalibur-backup` does that copy and, unlike `cp`, can prove afterwards that it worked.

```bash
./gradlew :excalibur-backup:installDist
B=excalibur-backup/build/install/excalibur-backup/bin/excalibur-backup

# 1. Stop the node and wait for the process to exit.
#    Under a supervisor, stop it through the supervisor: `systemctl stop excalibur` and
#    `docker stop excalibur` both return only once the process has exited, and a signal sent
#    around them gets the node restarted under you.
#    Started by hand, find it by either way it can be launched. bin/excalibur-api and
#    ./gradlew :excalibur-api:run name the main class; `java -jar excalibur.jar` names only the
#    jar. The MCP server is launched with `-cp excalibur.jar`, not `-jar`, so it never matches.
#    No pid file is written, so exactly one match is required rather than guessed at.
pids="$(pgrep -f -- 'com\.eonmux\.excalibur\.api\.ExcaliburApplication( |$)|-jar ([^ ]*/)?excalibur\.jar( |$)')"
[ "$(printf '%s\n' "$pids" | grep -c .)" -eq 1 ] \
  || { echo "expected one node, found: ${pids:-none}"; exit 1; }
kill -TERM "$pids"
#    Up to excalibur.api.shutdown-timeout-seconds (30 by default) while it drains and publishes.
while kill -0 "$pids" 2>/dev/null; do sleep 1; done

# 2. Take the image.
$B snapshot --data-dir /var/lib/excalibur/data --out /backups/excalibur-$(date +%F)

# 3. Restart.
EXCALIBUR_DATA_DIR=/var/lib/excalibur/data java \
    --enable-native-access=ALL-UNNAMED --add-modules=jdk.incubator.vector -jar excalibur.jar
```

The image is self-describing: the payload, plus a manifest naming every file with its length,
its CRC32C and its SHA-256, the format versions, and the epoch the image is coherent at. Verify
it before you need it, not after:

```bash
$B verify --snapshot /backups/excalibur-2026-09-14 --deep
```

`verify` checks in both directions — every named file must be present and match, and every
present file must be named — so a file added to or removed from the image is caught as well as
one that rotted. `--deep` additionally compares SHA-256, and hands every file to the checker for
its format, which is what turns "these bytes are unaltered" into "these segments and graphs will
open" — a checksum proves only that a file is the one that was copied, so damage already there at
the copy verifies faithfully without it:

- Segments and `catalog.dat`, HNSW graphs and their node mappings, quantiser codebooks and
  LSH tables go to the engine's own checkers, on a scratch copy, because several of them repair
  what they open. Proven means every entry's checksum, the catalog's header and record CRCs, or
  the seal a clean close writes. A node mapping names each node's chunk at version 3 and its
  document at versions 1 and 2; one at a version this build does not read fails the image.
- Everything else goes to `excalibur-fsck`'s checkers, read-only, where the file lies — the same
  dispatch `excalibur-fsck` surveys a live directory with. Write-ahead logs have their header's
  CRC and format version checked and every record replayed against its checksum — a log with no
  header, which an older build wrote, is healthy and unproven, and one a newer build wrote fails
  the image; `routing.dir` is checked against the CRC32C that ends it; the
  lexical store is checked as one structure — its manifest against the CRC32C on its last line,
  every column of every segment the manifest names, each named segment's key table against
  `seg-N.keysum` and its tombstones against their CRC32C, and every line of `erasure.log`
  against its own; the Lucene chunk index, `lucene-chunks/`, which a node on the Lucene engine
  keeps instead, is checked as one structure too — every file of every segment its commit point
  names against the checksum in its footer, reported as one verdict on the directory — and its
  `erasure.log` line by line, by the parser the index opens it with; the graph erasure ledger has
  every record checked. A term sketch an earlier
  build kept beside a segment (`segment_<N>.tfs`), in an image that build took, is reported healthy
  and unproven: nothing in this build reads it, so its contents prove nothing either way, though its
  length and digests are still held to the manifest like every file's. A compaction's
  staged pair, `segment_<N>.hnsw.compact` and `segment_<N>.hnsw.compact.docmap`, comes here too,
  though each is in a format the engine checks: while both are there the compaction never
  swapped, the node discards the pair on open, and a torn pair is a leftover that does not fail
  the image; a staged mapping alone is the one the swapped graph matches, and is verified.
- The document registry, the source catalog and the source status history are proven against the
  CRC32C their closing line carries, over every byte before it, and held to what their reader
  requires — a header version it reads and a record count that matches their lines. The in-flight
  journal is proven line by line, each against the CRC32C it ends with; a last line cut short is an
  append that never finished, which the node skips, and does not fail the image. A registry,
  catalog or journal its reader would refuse fails the image; a status history the node would only
  discard does not. A file of any of these written before its format carried a checksum is held to
  its count and header alone, and reported unproven.
- A tenant's built graph is checked as one structure, by the checks the node runs before it serves
  one: `edgestore.meta` against its CRC32C, each column against the length and CRC32C the
  descriptor records, `entities` and `relations` against the trailer on each `.idx`,
  `entity_vectors.vec` against the CRC32Cs in its header, and every file of `labels/` and
  `documents/` against its Lucene footer. Damage fails the image. A graph an older build wrote is
  reported unproven, and one a newer build wrote fails the image. The scratch of a build or a
  compaction, and a `graph.previous` or `graph.retired` beside a served graph, are reported
  unchecked: the node never reads them.
- Some files carry nothing to prove them by: a `routing.dir`, a lexical `manifest`, key table,
  tombstone file or `erasure.log` an older build wrote, before those formats carried a checksum —
  held to their structure and record count until the node rewrites them — and a file in
  `chunk-index` beside no segment the manifest names.

The report counts the structures proven and lists every one that was not, with why, rather than
leaving them out, which would read as though nothing went unverified.

Restoring verifies the image first, to the same depth `verify` does by default — every length and
CRC32C — and `restore --deep` adds the SHA-256 comparison and the format checkers, which is worth
the time whenever the image has not already been through `verify --deep`:

```bash
$B restore --snapshot /backups/excalibur-2026-09-14 --target /var/lib/excalibur/data --deep
```

An image that does not verify is refused and the target is left exactly as it was — exit 3, and
nothing written. A target that already holds something needs `--force`, because a restore
replaces a data directory wholesale rather than merging into one; a lock file a stopped node left
does not count, and nor does the `lost+found` of a filesystem mounted at the target. A target
that is not empty is refused with exit 4 before its lock is tried; one a node, a repair or another
restore holds is refused with exit 7 — so a running node's volume, which is never empty, gets 7
only under `--force`. A `--target` that is a regular file exits 6.
Afterwards, start the node against it: it rediscovers the segments from the catalog, replays each
write log, and serves the same answers the node it was taken from served. No import step and no
reindex.

The target is replaced in place — never renamed — so it can be a mount point such as a container
volume, and only the target itself has to be writable. Under the target's lock, the image is
copied into `.excalibur-restore-staging-*` inside the target and forced to disk; then the
target's previous entries are moved into `.excalibur-restore-replaced-*` and the staged ones into
place, one rename each, and both scratch directories are deleted. Each phase is recorded in a
journal, `.excalibur-restore`, before it starts:

| If it stops... | ...the target holds | and then |
|---|---|---|
| while the image is copied | its previous contents, untouched | the next restore discards the partial copy |
| on a rename that fails | its previous contents, put back on the spot | the error says so; nothing else to do |
| on a crash while entries move | a mixture, with the journal | the node refuses to start on it and `excalibur-fsck` reports it; run the same restore again, which completes it — or, if it was unwinding, undoes it — before anything else |

At no point are the previous contents deleted before every entry of the image is in place.

A data directory mounted from a disk or ext4 volume of its own holds that filesystem's
`lost+found`, owned by root and unreadable to the node's user. It belongs to the filesystem, so
none of the tools treats it as data: `snapshot` neither opens nor copies it, `restore` leaves it
where it is — it is never moved into the scratch directories, and a target holding nothing else
but a stopped node's lock file is empty, so a fresh volume needs no `--force` — `excalibur-fsck`
does not report it, and the node does not take it for a namespace. What is recognised is a
directory named `lost+found` directly in the data directory, whether or not that directory is a
mount root when the tool runs; a regular file of that name, or one deeper down, is treated like
any other file. Because no image carries a `lost+found`, an image taken on one volume restores
onto another, or onto a plain directory, and each target keeps its own; an image an older build
took that does carry one is verified and restored without it. A snapshot's `--out` can be a
freshly mounted backup volume that holds only its `lost+found`.

**Take the image with the node stopped.** The state is spread over many files, written two
different ways: the catalog, the manifests and the registries are replaced by an atomic rename,
while the segments, their write logs and the HNSW graphs are written in place through their
mappings. Nothing orders one file against another. A copy taken while the node is writing can
catch a catalog naming a segment the copy does not yet hold, or a mapping caught half-flushed. A
clean `SIGTERM` shutdown is the only moment at which every file describes the same instant.

The tool enforces this two ways. A running node holds an exclusive operating-system lock on its
data directory, the file `.excalibur-lock`, and the snapshot takes the same lock for the length of
the copy: a directory a node holds is refused with exit 7, naming the node's pid, and a node
started during the copy fails to start. It also fingerprints the directory before and after the
copy and refuses an image whose source moved underneath it, with exit 5 — which catches a writer
that does not take the lock, such as an older build. `--allow-live` downgrades both refusals to a
warning and stamps the image `LIVE_UNSAFE` rather than claiming a consistency it cannot
establish. The lock file is never copied into an image. A directory holding the journal of a
restore that did not finish, `.excalibur-restore`, is refused with exit 6 — its files may be a
mixture of two states, and running the same restore again is what completes it — as are a
`--data-dir` that is not there and an `--out` that is a file. There is no online-backup mode. Stopping
the background workers while the write path kept accepting writes would produce something that
looked like a consistent image and was not, which is worse than having none.

If a hot copy is the only option, take it knowing what it is worth. Every write-log append is
fsynced before it is acknowledged, so the acknowledged writes are on disk; what an inconsistent
copy loses is whatever the catalog and the segments disagree about, not the corpus.

`--exclude-derived` leaves out what something will rebuild — the lexical chunk index
(`chunk-index/`, or `lucene-chunks/` under the Lucene engine), a tenant's built edge store and the
quantiser codebooks — at the cost of a reindex and a graph build on the far side. A lexical index's
`erasure.log` goes with the index and never without it: its promises are all about text in that
index, and an erasure empties storage first, so the reindex that rebuilds the index reads nothing
they would have removed. The HNSW graphs and their node mappings are never left out, derived though they
are, because nothing rebuilds them: deleting a `.hnsw` gives an empty graph attached to a
populated segment, not a repopulated one. A mapping an interrupted compaction staged
(`segment_<N>.hnsw.compact.docmap`) is kept with them for the reason below. The write-ahead logs
are never left out either.

Three things are never copied, and each is reported under `omitted` with the reason: staged names
a crash left behind — a `.tmp`, a compaction's `.compact` or `.compact-*`, a split's
`segment_<N>.dat.left` and `.right`, `document-registry.<N>.new`, a staging log's `.rewriting` or
`.erasing`, `asserted.last-id.writing`, a graph build's `.body` and `.assembled` — which nothing
reads; JVM heap dumps (`*.hprof`), which are a record of a
process rather than state and roughly the size of its heap; and the term sketches an earlier build
kept beside its segments (`segment_<N>.tfs`, reported `OBSOLETE`), which nothing in this build reads
and the node deletes when it starts. A restore of an image an earlier build took verifies those
sketches with the rest of the image, since the manifest certifies their bytes, and then leaves them
out of the restored directory. What each file is comes from the classification `excalibur-fsck`
surveys a directory with, so what a snapshot leaves out as scratch is exactly what fsck reports as a
staging leftover — apart from a compaction's staged `segment_<N>.hnsw.compact`, copied with the
staged mapping whose meaning it decides — and a file neither recognises is kept.

`excalibur-backup <command> --help` prints that command's options and the exit codes, and exits
`0` without touching anything.

**If you copy the directory by hand instead**, two things the tool handles that `cp` and `rsync`
do not:

- **Preserve sparseness.** Write-ahead logs are mapped at 64 MiB and HNSW graphs at 755 MiB
  apiece, so a node holding 50 MB of data occupies 50 GB apparent. `cp -a --sparse=always`, or
  `rsync -S`; without it you write gigabytes of zeroes.
- **Copy the `.compact` files, and never one without the other.** An HNSW compaction stages its
  replacement as `<graph>.hnsw.compact` and `<graph>.hnsw.compact.docmap`, then renames them into
  place in that order. Those two files are the crash-recovery record: on the next open, a staged
  graph still present means the swap never started and both are discarded, and a staged mapping
  alone means the graph was already replaced and the mapping rename has to be finished. A filter
  that excludes `*.compact` but keeps `*.compact.docmap` turns a recoverable interruption into a
  graph whose node numbering and node-to-chunk mapping disagree, which answers with the wrong
  chunk rather than failing.

### Checking a data directory

`excalibur-fsck` verifies a stopped node's files against their checksums and reports what it
finds. Use it when a node will not start, after a crash or a full disk, and before trusting a
directory you restored by hand.

```bash
./gradlew :excalibur-fsck:installDist
excalibur-fsck/build/install/excalibur-fsck/bin/excalibur-fsck /var/lib/excalibur/data
```

`excalibur-fsck --help` (or `-h`, or `help`, anywhere on the line) prints the flags and the exit
codes and does nothing else, so it is safe to run against a node you are unsure about. `--repair`,
`--json` and `--strict` take no value: `--repair=false` is refused with exit 2 rather than read as
either `--repair` or its opposite.

Without `--repair`, no file is opened for writing. Most are mapped read-only — enforced by the
kernel, because several of the engine's own open paths stamp headers or migrate formats on the
way in — and the rest are streamed past a digest without being mapped at all, which is what lets a
file too damaged to open still be judged. Each is reported as one of:

| Status | Means |
|---|---|
| `INTACT` | Bytes were weighed against a stored checksum and matched. The only status that is a claim of soundness |
| `CORRUPT` | Bytes were weighed against a stored checksum and did not match |
| `UNSEALED` | A writer still holds it, or a crash cut its last write short and the node cuts that write off when it next opens the file. Deliberately not the same statement as intact |
| `LEGACY_UNPROTECTED` | Structure proven whole, but the format carries no checksum, so the contents cannot be verified |
| `UNCHECKED` | Not a format this tool knows, or one that carries nothing to check against. Not evidence of damage and not evidence of health |
| `MISSING` / `UNREADABLE` | Named but absent; or a device or permission problem, or a header naming a format version this build does not read — the node refuses such a file too, so it fails the run and is put to an operator rather than moved aside |
| `NOT_DATA` | A JVM heap dump (`*.hprof`) a node wrote into the directory. Reported with its size and never read: not engine state, so it neither passes nor fails anything, `--strict` included. Point `-XX:HeapDumpPath` elsewhere and move it there |

A file can also be `INTACT` and still only *partly* verified — an older segment whose entries
carry checksums but whose slot table does not is the case that matters. Calling it
`LEGACY_UNPROTECTED` would be false, since its entries genuinely were weighed, so it keeps
`INTACT` and the shortfall is counted on its own axis and named in the detail line.

The unverifiable counts are all reported separately and described in words, because "no damage
found" over a directory half of which could not be checked is not the same answer as one over a
directory that could. `--strict` exits non-zero on any of them, partly-verified included, which
is how you ask for proof rather than the absence of doubt. `--json` emits the whole report as
one document.

It also checks across files: a catalog row naming a segment that is not there, an index with no
segment, a staged file a rename never published.

A namespace's graph staging logs — `entities.labels`, `relations.labels`, `triples.log`,
`entity_text.log`, `erasure.log` and `withdrawals.log` under `<namespace>/graph-staging/` — are
replayed record by record, each through a read-only inspection that lives beside the code the node
opens and builds from it with, so the verdict is the node's:

- Every record matched its checksum: `INTACT`, with the count proven (labels, staged facts,
  snippets, or the erasures and withdrawals still owed). A triple or entity text log an earlier
  build wrote is read in its own version and says the node rewrites it on its next open. For
  `erasure.log` the count also says how many outstanding entity erasures name an id nothing in the
  namespace holds — no staged label and no published graph — which the node discharges when it
  next opens the namespace, since the only entity such a request could erase is whichever is given
  that id next.
- The log ends in bytes that do not read as a record, with nothing readable at any offset after
  them: `UNSEALED`. That is what a process killed mid-append, or before the force that would have
  made its last appends durable, leaves, and the node cuts those bytes off when it next opens the
  log, keeping every record before them — so it is not damage, it does fail `--strict`, and the
  repair plan leaves it to the node. The bytes may be whole records that fail their checksums as
  well as a partial one: in `triples.log` a staged fact is acknowledged only once it is forced, so
  a record that never reached the device intact was never acknowledged. A file shorter than its
  16-byte header whose bytes are the start of that header is `UNSEALED` too: its creation was cut
  short, and the node starts it afresh.
- A label interner is judged by one more question. A label is forced to the device before its id
  is handed out, and new labels that arrive together share one force, so a crash during it can
  leave any of them damaged — the last, or one whose pages reached the device after those of the
  labels behind it — and none of their ids was handed out. So damage in an interner, with or
  without intact labels after it, is `UNSEALED` when nothing names an id at or past it — not the
  staged facts, the entity text, the graph published beside the staging directory, nor an
  outstanding erasure or withdrawal — and the report says how many intact labels the node cuts off
  with it. When something does name such an id, a label was lost after it was written, the node
  will not give those ids to new labels, and the interner is `CORRUPT`. So it is when the graph
  published beside it has a damaged or missing dictionary of the same kind: the node verifies that
  dictionary against its checksum before trusting the highest id in it, cannot tell which ids a
  damaged one names, and refuses the cut rather than guess. Damage in the other kind's dictionary
  does not change the verdict.
- Other damage the node refuses — a record that fails its checksum with an intact record after
  it, or a file shorter than its header whose bytes are not the start of it: `CORRUPT`, and left
  for an operator (below). The node refuses the label interners and the entity text log when it
  opens them, and a corrupt `triples.log` fails every graph build and erasure.
- A header naming a version this build does not read: `UNREADABLE`, as for any other file.

The `erasure.interrupted` marker beside them says the graph is withheld until the erasures it still
owes are applied. The node writes it empty and reads only whether it is there, so an empty one is
`INTACT`, and one holding bytes is `UNCHECKED`.

`asserted.last-id` beside them is not a log but one checksummed value: the highest fact id the
namespace has handed out to `POST /v1/graph/facts`. It is recorded before any id in it is
returned, so ids stay unique after the newest asserted facts have been retracted or erased and the
clock set back. A record that matches its checksum is `INTACT` and names that id; any other is
`CORRUPT` and left for an operator, since the node refuses to assert facts in that namespace until
it is restored from a backup or removed. A leftover `asserted.last-id.writing` is an unfinished
rewrite the node deletes on open.

A namespace's built graph, `<namespace>/graph/`, is checked as one structure, by the same checks the
node runs before it serves one:

| File | `INTACT` means |
|---|---|
| `edgestore.meta` | the CRC32C at its end matched every byte before it |
| each of the 13 edge columns | its length and CRC32C are the ones the descriptor records |
| `entities.idx`, `relations.idx` | the CRC32C in the trailer matched the index, and the index is the size its header implies |
| `entities.dat`, `relations.dat` | its length and CRC32C are the ones its index's trailer records |
| `entity_vectors.vec` | the header's CRC32C matched, and so did the CRC32Cs it records for the presence flags and the vectors |
| `labels`, `documents` | one verdict per Lucene index: every file of every segment matched the CRC32 in its footer |

- `CORRUPT` or `MISSING`, in any file: the node does not serve the graph. It logs an `ERROR` naming
  the file, graph queries answer that no graph is built, and staging, builds and erasures carry on;
  `POST /v1/graph/build` replaces the graph from staging.
- `LEGACY_UNPROTECTED`: written by a build before these checksums. Its structure and sizes are
  checked and nothing more; the node serves it, and the next build replaces it with a checksummed
  one.
- `UNREADABLE`: a header naming a version this build does not read, which the node refuses.
- A `graph.previous` or `graph.retired` with nothing served in its place is checked the same way,
  since the node restores it on open. Beside a served graph, it is a copy the node deletes on open,
  and is reported `UNCHECKED` — it may hold facts an erasure removed, so it is left for the node to
  delete. The scratch in `graph.building` and `graph.compacting` is `UNCHECKED` too: nothing reads
  it, and the node deletes it when the namespace next opens and again before it discharges an
  erasure. While an erasure is owed against the graph, a `graph.compacting` directory is the sign
  the node reads that one was interrupted, and it stays until what is owed has been applied. Either
  may hold what an erasure removed, so neither is moved.
- Any other file in a graph directory is `UNCHECKED`; the next build replaces the directory whole.

A node on the Lucene lexical engine keeps its keyword index in `lucene-chunks/`, and fsck checks
that directory the way it checks a graph's Lucene indexes: from the commit point, every file of
every segment against the CRC32 in its footer, reported as one verdict on `lucene-chunks`. It is
`CORRUPT` when a file fails its footer, a file the commit names is missing, or files are there with
no commit point at all; the node will not open such an index. A directory holding only Lucene's
`write.lock` was created and never committed, and is not judged. The `erasure.log` beside the index
is the native store's format and is checked line by line, by the parser the index opens it with.
Damage to either goes to an operator (below), never into the quarantine.

Three files are judged by what the node does with them rather than by name alone:

- **`chunk-index/seg-N.keymap`, a lexical segment's lookup table**, is a derived file the store
  rebuilds by itself from the segment's names when it is missing, the wrong size, or does not
  match the checksum in `seg-N.keysum`. One that fails is reported `CORRUPT` and not counted as
  damage: it does not set exit code `1` or fail `--strict`, the summary counts it separately
  (`corruptRebuiltOnOpen` in `--json`, where each file also carries `damage`), and the repair plan
  moves it aside. Only corruption is excused: a lookup table the operating system will not read —
  an I/O error, a permission refused — is `UNREADABLE` and fails the run, because that says
  something about the device rather than about one derived file. Every other derived file is
  rebuilt only by a reindex or a retrain, so its damage fails the run. The rest of
  the key table — `seg-N.keys`, `seg-N.keyidx`, `seg-N.keysum` — and `seg-N.tomb` and
  `erasure.log` are the opposite: damage to any of them fails the run and goes to an operator,
  never into the quarantine, because a tombstone file or erasure log moved aside reads as nothing
  ever having been erased, and the names are the one part of a segment nothing reconstructs.
- **`source-status`, how each source's last crawl ended**, is not derived and nothing rebuilds it,
  but nothing the node serves depends on it either: a node that cannot trust it logs that, treats
  the history as empty, reports each source from its next run, and re-crawls each at the first
  check after startup, since no finished crawl of it is on record. So a `source-status` its
  reader will not take — a record count that disagrees with its records, a checksum that does not
  match its bytes, no header, or a version it does not read — is reported `CORRUPT`, counted with the
  lookup tables under `corruptRebuiltOnOpen` rather than as damage, and moved aside by the repair
  plan — what is lost either way is the history, never indexed data. As with a lookup table, one
  the operating system will not read is `UNREADABLE` and fails the run.
- **`erasure-receipts`, what each recent document erasure did**, is checked and excused the same
  way: its format is the same count-marked, checksummed layout, and the node discards a set it
  cannot read. What is lost is the readback, `GET /v1/erasure/{request_id}` answering `404` for the
  erasures it described — never the erasures, which were carried out when they were requested.
- **`segment_<N>.hnsw.compact.docmap`, a compaction's staged mapping**, means one of two things.
  Beside `segment_<N>.hnsw.compact`, the compaction never swapped its graph in: both are staging
  leftovers the node would discard, and the repair moves the mapping aside before the graph —
  the other order, interrupted between the two, would leave a mapping the node reads as a
  finished swap. Alone, the swap completed and this is the only mapping that matches the graph;
  the node installs it over `segment_<N>.hnsw.docmap` on its next open. It is then verified,
  reported as `compacted-mapping-pending` (a warning, not damage), and never moved by a repair.

Repair is off by default — without `--repair` the plan is printed and nothing is touched. With it,
the tool writes, stating each write before it makes it, and **no repair ever deletes anything**:

- A damaged file, an index whose segment is gone, or a staged file a rename never published is
  moved into a quarantine directory byte for byte, so the action is reversible by hand. A graph
  staging log's unfinished rewrite (`triples.log.erasing`, or a `.rewriting` beside
  `triples.log`, `entity_text.log` or either label interner) is the exception: it may hold what an
  erasure removed, the node deletes it when it opens the namespace, and a quarantine would keep it,
  so it is reported and left for the node.
- A damaged built graph is moved into the quarantine as one directory, once however many of its
  files failed. The node serves nothing from it either way, and `POST /v1/graph/build` publishes a
  new one from the namespace's staging logs, which hold everything it was built from. Erasures
  accepted afterwards never reach the quarantined copy: delete it once the rebuilt graph serves, and
  never move it back into the data directory.
- A `catalog.dat` row naming a segment file that is no longer there is marked purged — written in
  place, through the engine's own catalog code — rather than cut out.
- A write-ahead log ending in a torn record, an append that never completed, has that record's
  opcode cleared in place: the one-byte write the log itself makes when an append fails its fsync,
  after which the log reads as ending before it. A log whose header was torn as it was created,
  with nothing written behind it, has the header's first byte cleared the same way; the node writes
  a fresh header when it next opens the log, as it would have without the repair.

The quarantine is a timestamped directory beside the data directory unless
`--quarantine-dir=<path>` names another; the default needs the data directory's parent to be
writable, and for a data directory named through a symbolic link it is beside the directory the
link points at. The quarantine must be outside the data directory once symbolic links and `..` are
followed. One inside it, or the data directory itself, is refused with exit code `2` before
anything is read. A check is refused as well as a repair: it writes nothing there, but it is how a
repair is rehearsed, and it should not pass a command line that goes wrong once `--repair` is added. A data directory at a filesystem root has nothing
beside it, so there the quarantine has to be named. A quarantine on another filesystem works as
well: a rename cannot cross, so each file is
copied, forced to disk and compared byte for byte before the original is removed. A damaged lexical
segment is a directory, and it crosses whole: every file in it is copied and forced, the copy is
checked to hold exactly the same entries with the same bytes, and only then is it published in the
quarantine and the original directory removed. What it refuses to attempt matters as much:

| Left for an operator | Why |
|---|---|
| A damaged `catalog.dat` | Segment files are rediscovered on start-up, but lifecycle state, integrated offsets, source ids and epochs live only there. A node that starts without them looks like a first start |
| A damaged `routing.dir`, or a slot pointing at a missing segment | Which hash slot belongs to which segment after a split is not derivable from file names. That is why the directory is written down |
| A write-ahead log damaged in the middle | The records behind the damage were fsynced and acknowledged. Trimming past them would destroy committed writes, and so would moving the file aside — nothing rebuilds a log the way a reindex rebuilds an index |
| A write-ahead log whose header is damaged, or whose start was zeroed, with records behind it | The version the header names cannot be believed, or no header is left to name one, and the records behind it were acknowledged. It is damage, not a newer build's log — whose header's checksum would match — so restore the segment from a backup or a replica |
| A damaged `segment_<N>.hnsw.compact.docmap` with no `.hnsw.compact` beside it | The graph already holds the compacted numbering, and without this mapping it would be served through the pre-compaction one — wrong documents rather than an error. Restore the graph and both mappings together, or reindex the segment |
| A damaged lexical store `manifest` | A store without its manifest opens as a new, empty index and deletes every segment the empty manifest does not name. Restore the manifest from a backup, or remove the whole `chunk-index` directory and reindex |
| A damaged Lucene chunk index (`lucene-chunks`) | The node will not open a commit that fails its checksums, but the index may still hold text an accepted erasure has not yet reclaimed, and a quarantined copy would keep it. With the node stopped, delete the whole `lucene-chunks` directory — its `erasure.log` with it, since every promise there is about text in this index — and reindex, or restore the directory whole from a backup |
| A damaged `erasure.log`, in `chunk-index` or `lucene-chunks` | Every promise in it was forced to disk before its caller was told the erasure was accepted, and a log that is not there owes nothing, so every erasure it holds would lapse. The keyword index does not open until the log reads cleanly. Restore it from a backup |
| A damaged built graph with a `graph.previous` or `graph.retired` beside it | With the graph moved away the node would restore that copy and serve it, and a copy an erasure compaction replaced still holds what the erasure removed. Start the node once, which deletes the copy beside a served graph, or delete the copy, then repair again — or `POST /v1/graph/build`, which replaces the damaged graph without either. The move is checked again as it is made |
| A damaged built graph beside a damaged label interner | The graph's dictionary may be all that still names the ids past the interner's damage. Moved away, the node would cut those ids off and hand them to new labels, serving one entity under another's name. Restore the namespace's `graph-staging` directory and graph from a backup. The move is checked again as it is made |
| A damaged graph staging log | Nothing rebuilds one, and the node opens a missing one as empty. Moved aside, a label interner hands its ids out again under the published graph, so entities are served under other entities' names; `triples.log` empties the next graph build; `entity_text.log` leaves entities nothing to be ranked or embedded by; `erasure.log` and `withdrawals.log` forget what is still owed. Restore the namespace's `graph-staging` directory from a backup, all its logs together, since they refer to one another by id |
| Anything `UNREADABLE` | A device or permission problem, or a header naming a format version a newer build wrote. Either way nothing is known about the contents, and a newer build's file is not damaged. A newer build's write-ahead log is never trimmed, and is not moved aside even when its segment is gone |

Exit codes: `0` no damage, `1` damage found, `2` the command line was wrong or the data directory is missing or not a directory, `3` the check itself failed — which says nothing about the directory and must not be read as `0` — and `4` `--repair` was refused because a node or another tool holds the directory.

`--repair` takes the data directory's lock before reading anything, so it can never write under a
live node, and a node cannot start while it runs. A check without `--repair` writes nothing and
proceeds against a held directory, warning that the files may change under it. A data directory
holding `.excalibur-restore` — a restore that was interrupted — is reported as damage for the
operator: re-run the same `excalibur-backup restore`, which finishes or undoes it.

---

## Troubleshooting

| Symptom | Likely cause | Fix |
|---|---|---|
| `Server is not configured for text queries: this node has neither an embedding client nor a lexical index` | Not a missing model on its own — without one the node still answers from BM25. Both retrieval paths are gone, so the chunk lexical index also failed to open | Search the startup log for `Chunk lexical index unavailable` and fix what it names (usually the data directory); configure an embedding endpoint as well if you want vector retrieval |
| Results look like noise / no relevant matches | The `excalibur.llm.embedding-model` config changed between ingestion and query runs | Reingest with the current model — old vectors are incompatible once the embedding model changes |
| `Field 'query' is required and must be non-empty` | Request body is missing the `query` field | Send the query text in the `query` field; the HTTP API does not accept raw vectors — see [Why no client-side vectors?](#why-no-client-side-vectors) |
| `hnsw.queueDepth` keeps growing | Integration worker falling behind | Check logs for errors; slow down ingestion; increase hardware |
| All LLM calls failing | A circuit breaker tripped. Embeddings, relevancy scoring, query expansion, relation extraction, the graph rerank, the graph question embedding and the graph build's entity embedding each have their own, so check which on `breakers` in `/v1/stats`: relevancy scoring stopping while ingestion continues is `llmRelevancy`, the reverse is `embedding`, queries losing their expansions is `queryExpansion`, a graph that stopped growing is `graphExtraction`, graph answers no longer reranked by the model is `graphRerank` (or `graphQueryEmbedding` for the vector rerank), and a build that published entities without vectors is `graphBuildEmbedding` | Wait for the cooldown (default 60s), after which one probe is admitted. Confirm API key/endpoint: a 401 or 403 is logged once per client at ERROR, saying whether a key was sent and which of `excalibur.llm.chat-api-key` / `excalibur.llm.embedding-api-key` / `excalibur.llm.api-key` to set. Queries still work without LLM scoring. |
| Queries return nothing on a fresh node, but `coverage` reads `1.0000` | Not a cold-start indicator. `/health` coverage counts the segments a query reads, and an empty segment is read as readily as a full one, so it reads `1.0000` and `/health` reports `ready` and `healthy` | Look at `/v1/stats` instead: `entries.total` and `segments.active` are `0` until something is indexed |
| A node answers `200` to everything but its results are getting worse | A circuit breaker has opened: the embedding one drops retrieval to lexical-only, the relevancy one bypasses stage 4's relevancy scoring, the query-expansion one searches every query as typed, and on the graph route the rerank one keeps the BM25 order and the question-embedding one skips the vector rerank; the graph build-embedding one publishes a build's entities without vectors | `breakers` on `/v1/stats`, or `excalibur_circuit_breaker_state` on `/metrics`. Alert on `> 0` for any `breaker` label |
| `hnsw.queueDepth` grows without bound while `coverage` stays `1.0000` and `/health` stays healthy | The index orchestrator is dead | `workers.indexOrchestratorRunning` on `/v1/stats`, `indexerRunning` on `/health`, and `/health/ready` answers `503` with `indexer` in `failed` |
| Vector search returns fewer results than the corpus should hold, with no error | One or more segments came up without their vector index and are serving key-value data only | `vectorIndex.segmentsWithoutIndex` on `/v1/stats` names each segment and why |
| A rolling restart drops in-flight requests | The load balancer was still choosing the node when it stopped | `POST /v1/drain`, wait for in-flight work to finish, then restart. `/health/ready` answers `503` for the duration |
| A source keeps being re-crawled after you erased its documents | Document-scoped erasure does not deregister the source; only `scope: "source"` does | `DELETE /v1/ingest` to stop the crawl, or erase with `scope: "source"` |
| `POST /v1/erasure` returns 404 | The route is not registered, which the packaged server never does - it wires an erasure service on every start, whether or not the ingestion pipeline came up. So this is either a path that is not quite `/v1/erasure`, or a host embedding `ExcaliburDBServer` directly and never calling `withDocumentErasure` | Check the startup log's registered-endpoint line: it names `/v1/erasure` when the route is there |
| `/v1/erasure` reports `documents_not_found` for a document you can query | Its registry entry is gone, so the chunk ids it named are unknown; the chunks are still in storage | Reindex the source, which re-registers the document, then erase it |
| A source stops being re-crawled after a restart, and `/v1/ingest/status` does not list it | Its target is no longer allow-listed, so restoring it was refused; the startup log names it | Put the root or host back on `excalibur.ingest.allowed-roots` / `excalibur.ingest.allowed-hosts`, or `DELETE /v1/ingest` if the source is finished |
| A re-crawl reingests everything and tombstones nothing | `<data dir>/document-registry` is missing, so change detection reads every document as new | Restore the data directory whole; the registry belongs with the segments it describes |
| Node fails to start with `RegistryLoadException` naming a record count or saying its checksum does not match | `<data dir>/document-registry` was cut short by a crash, so it omits documents the node is still serving, or its bytes were altered after it was written. It is refused rather than loaded, because a shorter or altered registry silently makes documents unerasable and unreindexable | `excalibur-backup restore` from the last image. Deleting the registry also starts the node, at the cost of a full reingest on the next crawl |
| A node refuses to start after a crash or a full disk, naming a file | Something under the data directory is damaged. Which file and how badly is the question, and guessing at it is how a recoverable node gets deleted | Stop the node and run `excalibur-fsck <data dir>`. Without `--repair` it only reads, and names what is damaged. `--repair` then writes: it quarantines what can be moved aside safely, marks purged a catalog row whose segment file is gone, and clears the opcode of a torn last log record — and leaves a damaged catalog or routing directory for you |
| `/v1/graph/query` answers that no graph is built for a namespace that had one, and the log has an `ERROR` saying the tenant "does not serve its graph" | A file of the built graph is missing, cut short or no longer matches its checksum; the log line names it | `POST /v1/graph/build` with that namespace's header rebuilds the graph from staging and serves it. Run `excalibur-fsck` with the node stopped first if you want to know whether the disk is at fault |
| A directory you restored by hand serves wrong or missing results | A partial copy: a `.hnsw` without its `.docmap`, a `*.compact` without its pair, or a sparse copy that dropped a file | `excalibur-fsck <data dir>` names the orphans and the mismatches. Take images with `excalibur-backup` instead, which classifies every file and can verify the result |
| A `WARN` at startup naming documents that "were being ingested when this node last stopped" | Those documents were half written when the node died, and their chunks are hidden until the ingest is redone. Not an error: it is the crash being cleaned up after | Nothing — the next crawl of that source re-ingests them and they become visible again. `POST /v1/erasure` removes them instead |
| `lexical.oldestErasureAgeMs` exceeds `lexical-max-latency-seconds` | The sweep that enforces the bound runs every tenth of it, so a reading just past the bound is ordinary; one far past it means the sweep is failing, and the node's log says why | Read the log for a failed compaction. Ingesting or reindexing anything also settles the backlog before the run finishes |
| `lexical.unreadableChunksDropped` is above zero, or `excalibur_lexical_unreadable_chunks_dropped_total` rose | A compaction found chunks whose stored text fails its checksum or cannot be decoded, and dropped them from keyword search so the rest of their segments could be rewritten; or an erasure was owed while a lexical segment could be neither read nor rebuilt, and the segment was removed. The node's log names each chunk or segment at ERROR | Check the disk under the data directory, run `excalibur-fsck` with the node stopped, and reindex the named chunks' documents from their source |
| `excalibur_query_unnamed_results_dropped_total` rose, or query answers are `degraded` at full coverage with a WARN naming segments whose results "carry no chunk identity" | Those segments' `.docmap` is missing or damaged, so their graph nodes name no chunk and cannot be returned | Run `excalibur-fsck` with the node stopped to confirm which mapping is damaged. Nothing rebuilds a mapping in place, and a compaction only re-keys the one it finds: restore the graph and its mapping together from an `excalibur-backup` image, or reindex the sources whose documents that segment holds |
| `lexical.unreadableSegments` is above zero, or `excalibur_lexical_unreadable_segments` is | A lexical segment failed its checksum or lost a file, so its chunks (`unsearchableChunks`) match no keyword query. The node's log names it at `ERROR` as it opens, with the reason | If `lexical.unreadable` says `rebuildable: true`, nothing: the next compaction rebuilds it, and `segments_rebuilt` on `/v1/compact/status` reports it. Otherwise its key table is damaged too — check the disk, and reindex the documents of the sources it served. The first erasure the node records removes such a segment, so copy it aside with `excalibur-fsck --repair` first if you want to keep it |
| A re-crawled document appears twice in results | Not the chunk index — it replaces a chunk identifier rather than appending. Check whether the source is listing one document under two ids | Compare the `document_id` values on the two hits — that is the chunk identifier, `source:document:chunk:N`: identical means a bug, different means the source |
| Node refuses to start: `Refusing to create segment N in <dir>: <other dir> already holds segment_N.dat` | Two volumes hold a file for the same segment index, usually from a volume set that changed between runs on an older build | Move or delete the stale copy — the one whose directory the catalog does not name — then restart |
| Node refuses to start naming two `excalibur.shard.volumes` entries that resolve to one directory | A symlink, a relative path or a `..` in the list makes two entries the same directory, which would give it two shares of the ring | Drop one of the two spellings |
| Node fails to start with `CatalogLoadException` | `<data dir>/source-catalog` was written by a build older than the end marker, was cut short by a crash, or its checksum does not match because its bytes were altered after it was written | [Upgrading a data directory](#upgrading-a-data-directory-written-by-an-older-build) — append the marker, or delete the file and re-register the sources |
| A `WARN` at start counting lexical segments written in an older format | They predate `index.meta` version 3, so they carry no column checksums; one older than version 2 also prunes against a looser bound and is read more slowly. Results are exact | Nothing: compaction upgrades a few on each pass, and the warning stops when none are left. `POST /v1/compact` with `{"force": true}` upgrades all of them at once |
| `UnsupportedClassVersionError` at launch | Java older than 22 | Run on Java 22 or later |
| `--enable-native-access=ALL-UNNAMED` warning | Missing flag | Pass it: the storage engine maps files through the Foreign Function & Memory API |
| Port already in use | Another process on 8080 | `EXCALIBUR_PORT=9090 java ...` |
| Process exits 1 with no message at all | A fatal startup error was lost before the async log appender drained | The shipped `logback.xml` declares `<shutdownHook/>` so the appender drains before exit; on a modified `logback.xml`, check that it is still declared |

### Upgrading a data directory written by an older build

Several on-disk formats differ from those older builds wrote. A node reads the old and the current form of each, but one of them needs a manual step. The last entries below are not formats: they are a file this build no longer keeps, and settings and figures it no longer has.

**`<data dir>/source-catalog` — a manual step is required.** The catalog of registered ingestion
sources ends with a marker line, `\#end|<count>`, written after the records are forced to
disk. Without it a catalog cut short by a crash is a file of whole, well-formed records — a node
comes back silently having forgotten the sources it acknowledged. A catalog written by an older
build has no marker, so the node **fails to start** with `CatalogLoadException` rather than
guessing which case it is looking at. Either append the marker, with `<count>` the number of
record lines:

```bash
printf '\\#end|%s\n' "$(wc -l < "$DATA_DIR/source-catalog")" >> "$DATA_DIR/source-catalog"
```

— or delete the file and re-register the sources with `POST /v1/ingest`. Nothing else in the data
directory is affected, and no indexed document is at risk either way.

Catalogs written by a build that had the marker but no version header need nothing: the header's
absence is what identifies them, since a crash takes the tail of a file and never its first line.
Such a catalog loads, its count is still checked, and the next registration rewrites it with a
version.

The catalog is version 3, whose marker, `\#end|<count>|<crc>`, adds a CRC32C of every byte before
it, so a record altered after it was written fails the start with a message saying the checksum
did not match. A version 1 or 2 catalog, and one with no header, carries no checksum; it is read
as before, `excalibur-fsck` reports it *legacy, unprotected*, and the next registration or removal
of a source rewrites it at version 3. An older build refuses a version 3 catalog and does not
start, so once this build has saved the catalog the node cannot go back without restoring an image
taken before the upgrade.

**`<data dir>/document-registry` — no step required.** The registry carries the same header and
end marker, for the same reason: without them a registry cut short by a crash is a file of whole
records that quietly omits documents, leaving their chunks in storage where no erasure or reindex
can name them. A registry from an older build has neither line, is read as the older format, and is
rewritten with a version, a count and a checksum as the node starts, without waiting for something
to be ingested; if that save fails, the start continues with a `WARN` and the next save retries it.
From then on a short registry fails the start instead of loading, and the message names the count
it expected.

The registry is version 2, whose closing line, `\#end|<count>|<crc>`, adds a CRC32C of every byte
before it: a record altered in place fails the start with a message saying the checksum did not
match, where a count alone would have let it load. A version 1 registry, which carries only the
count, is read as before and rewritten at version 2 as the node starts, the same way a headerless
one is. An older build refuses a version 2 registry — it names the version it read and the one it
reads — and does not start, so a node that has run this build cannot go back without restoring an
image taken before the upgrade.

The `ETag` a record keeps for an HTTP document is an optional last field. A document whose record
has no tag gains one the first time a re-crawl finds it unchanged.

**`<data dir>/document-registry.in-flight` — no step required.** The in-flight journal is version
2, in which every line, its header included, ends with a CRC32C of its own bytes; a complete line
that fails it stops the start, because it may be the mark hiding a half-written document. The
journal exists only while documents are being ingested, and is deleted when nothing is in flight,
so a node that stopped with nothing in flight has none. One an older build left behind — version
1, with no checksums — is read as before and rewritten at version 2 as the node starts. An older
build refuses a version 2 journal and does not start; a node this build stopped with nothing in
flight leaves none for it to refuse, and otherwise rolling back needs an image taken before the
upgrade.

**The native lexical index — no step required.** `index.meta` is version 3, which adds a length
and a CRC32C for every column; a segment written by an older build keeps opening and keeps
returning exactly the same results, but without checksums damage to it goes undetected, and
`excalibur-fsck` reports it *legacy, unprotected*. A segment older than version 2 also stored each
postings block's score bound computed against that segment's own mean document length, which is
not the mean a query across several segments scores with, so such a bound could be exceeded and a
document that belonged in the top-k silently dropped. Version 2 and later store the ingredients
instead and compute the bound at query time; a segment older than that ignores its stored bounds
and prunes against the looser saturation ceiling — exact, and slower — and logs a `WARN` naming
itself at open. Expect those warnings after the upgrade; they are not data loss.
`lexical.outdatedSegments` on `/v1/stats` counts the segments still in an older format. Every
compaction rewrites a few of them, oldest first, up to the merge fan-in — including the one the
node's sweep asks for when nothing is being ingested — so they are upgraded without being asked
for, and `segments_upgraded` on `/v1/compact/status` reports each pass. `POST /v1/compact` with
`{"force": true}` upgrades all of them at once.

**`chunk-index/manifest` — no step required, and no rollback.** The lexical store's manifest is
version 3: its last line, `#end`, carries the number of segment lines and now also a CRC32C of
every byte before it, as eight hexadecimal digits. The count proves no line was lost; only the
checksum proves the lines that are there are the ones written — an altered segment name reads as a
well-formed line naming nothing, and the segment it used to name would be deleted as unreferenced.
A manifest that fails its checksum is refused exactly as one whose count disagrees: the store does
not open, and nothing is deleted. A version 2 manifest is read as before, its count checked and
trusted, and `excalibur-fsck` reports it *legacy, unprotected*; the first write of any kind —
an ingest, an erasure, a compaction — rewrites it at version 3. A version 1 manifest, which has
no count, is read and swept from by nothing, as before, and rewritten the same way. An older build
refuses a version 3 manifest — the chunk lexical index does not open, and nothing is deleted — so
a node that has written to its lexical store under this build cannot go back without restoring an
image taken before the upgrade.

**`chunk-index/seg-N.tomb` — no step required, and no rollback.** A segment's tombstones are
version 2: a header with a magic number, the version and the segment's document count, the marks,
and a CRC32C of every byte before it. Version 1 was the marks alone, and a cleared bit in it —
an erased document readable again — looked like any other set of marks. A version 1 file is read
as before, reported *legacy, unprotected* by `excalibur-fsck`, counted in
`lexical.outdatedSegments`, and rewritten at version 2 the next time a document in that segment is
erased or replaced, or gone once compaction rewrites the segment. A file that fails its checksum
keeps its segment out of every query, and the segment is never rebuilt, since which of its
documents are gone is what cannot be trusted. An older build reads a version 2 file as marks from
its first byte — the header would mark the wrong documents and hide the real marks — which is why
the manifest is rewritten at version 3 before the first version 2 tombstone file is written: an
older build refuses that manifest and does not open the store at all. Going back therefore needs
an image taken before the upgrade.

**`chunk-index/seg-N.keysum` — no step required.** Every segment written by this build has a
fourth key-table file recording the length and CRC32C of its names (`seg-N.keys`), their offsets
(`seg-N.keyidx`) and its lookup table (`seg-N.keymap`); the three files themselves are unchanged.
A segment with names or offsets that fail keeps out of every query and is not rebuilt, since a
rebuild reads the names; a lookup table that fails is rebuilt from the names. A segment written by
an older build has no such file: it is served exactly as before, its key table held to its
structure and reported *legacy, unprotected* by `excalibur-fsck`, and it is counted in
`lexical.outdatedSegments`, so compaction rewrites it with one. An older build ignores the file,
so it alone does not stand in the way of rolling back.

**`chunk-index/erasure.log` — no step required, and no rollback.** The lexical erasure log is
version 3, which ends every promise and confirmation line with a tab and the CRC32C of the line
before it, as eight hexadecimal digits. A changed byte in a key otherwise reads as a promise about
another name, which the store would discharge at the next compaction because it names nothing. A
line that fails its checksum stops the lexical store from opening, as a malformed line always has.
A version 1 or 2 log is read exactly as before, reported *legacy, unprotected* by `excalibur-fsck`,
and rewritten at version 3 before anything is next appended to it or settled from it. An older
build refuses a version 3 log, so the lexical store it would open does not; going back from a node
that has recorded or settled an erasure under this build needs an image taken before the upgrade.

**`segment_<N>.wal` — no step required; rollback needs an image.** A segment's write-ahead log is
version 2, which begins with a 16-byte header: the magic `EXWL`, the format version and a CRC-32
over both. Every record already carried its own checksum; what the header adds is a way to tell a
log a newer build wrote from a damaged one. A log whose sound header names a version this build
does not read is refused and left untouched — not replayed, not truncated — and the node does not
start, naming the file and the versions it reads; `excalibur-fsck` reports it `UNREADABLE` and puts
it to an operator. A log whose header fails its CRC is damage: the start is refused as for a log
damaged in the middle, and `excalibur-fsck` reports it `CORRUPT`.

A log an older build wrote has no header and is version 1. It is replayed and appended to exactly
as before, and `excalibur-fsck` reports it *legacy, unprotected* — its records are still checked,
but nothing in the file names their format. It is not rewritten in place: a header would have to
go where its first record is, which would move every record and invalidate the integrated offset
the catalog and the graph keep against it. It is replaced instead by a version 2 log when a
compaction or a split next gives its segment a fresh one. A version 1 log with no record in it —
every segment an older build compacted and nothing has been written to since — is given its
header as soon as the node opens it, since nothing has to move.

An older build reads the header as a damaged record. A log with records behind its header is
refused as damaged in the middle and that build does not start — it neither replays nor
overwrites anything — so a node that has written to a segment under this build cannot go back
without restoring an image taken before the upgrade. A log that holds only its header is read by
an older build as ending at offset 0, and its first append writes over the header; nothing is lost.

**`<data dir>/routing.dir` — no step required; rollback depends on splits.** The routing directory
is version 2, which ends with a CRC32C of every byte before it. Every slot value is a plausible
segment number, so a damaged slot used to read as a valid directory and route part of the
keyspace to a segment that does not hold it; now a directory that fails its checksum, or is not
exactly as long as its width says, is treated as one that cannot be read — the store reconstructs
it from the segment file names while the directory is at most twice its starting width (128
slots), and otherwise refuses to start, naming the file and saying the checksum did not match. A version 1 directory is read and
applied exactly as before, reported *legacy, unprotected* by `excalibur-fsck`, and rewritten at
version 2 the next time the directory changes — the next split, or a start that has to
reconstruct it. An older build cannot read version 2 and treats the file as missing: a store
whose directory is at most 128 slots wide is reconstructed exactly and starts, and a wider one
refuses to start, so going back from such a store needs an image taken before the upgrade.

**`segment_<N>.hnsw.docmap` — no step required, and no rollback.** A graph's node mapping is
version 3, and names each node by the chunk it embeds, `source:document:chunk:N`. Versions 1 and 2
named the document, which left a vector hit answering with a document key no chunk is stored under
— `include_text` came back `null`, hybrid retrieval could not fuse it with the BM25 hit on the same
chunk — and gave nothing to retire when a chunk was overwritten, so a re-posted document went on
ranking by every version it ever had. A node reads versions 1 and 2, and the integration worker
re-keys each such mapping the first time it runs over the segment after start-up, before it
integrates anything more into that graph: every node is matched to the live chunk in the same
segment whose stored embedding equals the node's vector exactly, and a node no live chunk matches —
the vector of a version that was overwritten or erased — is tombstoned. The mapping is written back
at version 3, and a segment that held nodes logs one `INFO` line saying how many were attributed
and how many retired. Until that pass, which the worker makes as soon as it starts, a segment's
hits still name documents. `excalibur-fsck` and `excalibur-backup verify --deep` accept every
version the node reads: a version 2 mapping is reported intact with a note that its entries name
documents, and a version 1 mapping, which has no checksum, is reported legacy as before. A mapping
at any other version — a newer build's — is reported `UNREADABLE` and fails both, because the
node refuses to open it. An older build refuses a
version 3 mapping, so a node that has run this build cannot go back without restoring an image
taken before the upgrade.

**`<data dir>/source-status` — no step required.** A build older than the file never wrote it,
so a directory it left has none, and every source reports from its next run exactly as it did
before the upgrade; the file appears when the first run ends. The file is version 5, which adds
when each source's last crawl ran to its end — what its re-crawl interval counts from across a
restart — to what version 4 held; a version 4 or older history is read with none on record, so
each source is re-crawled once at the first check after the upgrade. Version 4 added each source's
`documents_failed` to what version 3 held; a version 3 history is read with that count as 0. Its
marker, `\#end|<count>|<crc>`, carries a CRC32C of every byte before it; a history whose checksum
does not match is logged and treated as empty, as any history the node cannot read is. Versions 1
and 2 carry no checksum and are read as before. Every older version is rewritten at version 5 when
the next run ends. An older build does not read version 5: it logs the file as unreadable and
starts with no history, so rolling back loses the record of each source's last run, never indexed
data, unless a pre-upgrade image is restored.

**`<data dir>/erasure-receipts` — no step required.** A build older than the file never wrote it;
the first `POST /v1/erasure` after the upgrade creates it, and erasures made before then have no
receipt, so their `GET /v1/erasure/{request_id}` is `404`. An older build ignores the file, and a
backup keeps it as authoritative.

**`<namespace>/graph/` — no step required, but a rollback needs one.** A built graph now carries a
checksum for every file: `edgestore.meta` is version 2, recording each column's length and CRC32C
and a CRC32C of its own; each dictionary index is version 2, ending in the length and CRC32C of its
text and a CRC32C over the index; and `entity_vectors.vec` is version 2, whose 40-byte header adds
CRC32Cs of the presence flags, the vectors and itself. A graph an older build wrote is read as
before and served unverified — `excalibur-fsck` and `verify --deep` report it
`LEGACY_UNPROTECTED` — until the next `POST /v1/graph/build` replaces it with a checksummed one.
Nothing else changes: the staging logs are untouched, and the graph is derived from them.

An older build refuses the version 2 descriptor, dictionaries and vectors, so a node rolled back
over a graph this build wrote does not serve it. Before rolling back, stop the node and remove each
namespace's `graph` directory (and any `graph.previous` or `graph.retired` beside it) — they are
derived from `graph-staging`, which stays — then start the older build and `POST /v1/graph/build`
for each namespace.

**`<data dir>/segment_<N>.tfs` — no step required.** Older builds kept a term sketch beside each
segment, which ordered a query's segments by its terms. This build searches segments in no order
that depends on the query, reads no sketch, and deletes every `segment_<N>.tfs`, and any staging
file of one, the first time it starts, logging one INFO line with how many it removed. Until then
`excalibur-fsck` reports each as `NOT_DATA` — not damage, and not a failure under `--strict` —
and `excalibur-backup` leaves them out of a snapshot. An image an older build took still names
them: `verify` checks them against the manifest like every file, and `restore` leaves them out of
the restored directory. Rolling back is safe: an older build rebuilds a missing sketch from the
segment's live entries as it opens the segment, at a cost in start-up time.

**`excalibur.filter.*` settings — no step required.** `excalibur.filter.corpus-capacity`,
`excalibur.filter.segment-capacity` and `excalibur.filter.fingerprint-bits` sized the term filter
that ordered a query's segments, which this build no longer has. A node started with any of them
still starts, and logs a warning naming each: `<key> is no longer read: the term filter it
configured has been removed, and the line can be deleted`.

**Monitoring — the filter's figures are gone.** The `cuckoo` block of `/v1/stats`, the
`excalibur_cuckoo_*` families on `/metrics` and the `type=CuckooFpRate` MBean described that same
filter and are no longer published. A dashboard or alert keyed on them will find nothing; remove
it. The Cuckoo filter the native lexical index keeps per segment is rebuilt from its dictionary
every time the segment opens and has no figures of its own.

### Enabling debug logging

At startup, set `EXCALIBUR_LOG_LEVEL`:

```bash
EXCALIBUR_LOG_LEVEL=DEBUG java --enable-native-access=ALL-UNNAMED \
    --add-modules=jdk.incubator.vector \
    -jar excalibur.jar
```

On a node that is already running, change it over JMX. The shipped `logback.xml` registers the
`com.eonmux.excalibur:type=Logging` MBean. Its `setLoggerLevel(logger, level)` operation takes a
logger name, or `ROOT`, and a level, or a blank level to let a logger inherit its parent's again;
`getLoggerLevel` and `getLoggerEffectiveLevel` read them back. A change takes effect on the next
log call, and the `LevelChangePropagator`
carries the change onto the `java.util.logging` loggers the storage engine writes through, so the
two halves do not drift apart. This needs the JMX flags from the section above, and it is the
reason they are worth setting: raising the level to diagnose a live incident otherwise costs a
restart, which destroys the state being diagnosed.

To replace the configuration wholesale, pass your own file:
`-Dlogback.configurationFile=/path/to/logback-debug.xml`. Do **not** try to edit the shipped
`logback.xml` — it lives inside `excalibur.jar`. Its `scan="true"` never fires either: logback
watches only `file:` and `http:` URLs, and a `jar:` URL is not one.

---

## Programmatic Usage (JVM Embedded)

You can run an ExcaliburDB node inside a JVM application and call it directly instead of over
HTTP. `ExcaliburEmbedded`, in `excalibur-api`, opens a data directory through the same assembly
the server's bootstrap uses, so an embedded node and a served one over the same directory are the
same node: the same configuration keys and defaults, the same persisted document registry, the
same erasure, and the query route `POST /v1/query` would take.

**Nothing is on Maven Central.** `./gradlew publishToMavenLocal` installs all seventeen library
modules into `~/.m2`, so a coordinate dependency resolves there. The other six are not libraries:
`excalibur-bench` is a benchmark harness, `excalibur-integration` and `excalibur-test-bootstrap`
are test modules, `excalibur-fsck` and `excalibur-backup` are commands rather than something
to depend on, and `excalibur-coverage` is the build's own coverage reporting.

```bash
./gradlew publishToMavenLocal
```

A composite build is the alternative, and the better one while you are also changing ExcaliburDB:
it needs no publishing step and always matches your checkout.

```kotlin
// settings.gradle.kts of the consuming project
includeBuild("/path/to/ExcaliburDB")
```

```kotlin
// build.gradle.kts
dependencies {
    implementation("com.eonmux:excalibur-api:1.0.0-SNAPSHOT")   // ExcaliburEmbedded
}
```

One coordinate is enough. Every type the facade's methods take, return or declare they throw is either a JDK type or
one of its own in `com.eonmux.excalibur.api.embedded`, so nothing else has to be on the compile
classpath, and the modules underneath arrive at run time as `excalibur-api`'s own dependencies.
`excalibur-integration`'s `embeddedExampleTest` compiles and runs the example below against
exactly this coordinate, through the same variants its POM gives a consumer, and nothing else.
`excalibur-api` also brings Logback at run time, the binding the server logs through; an
application with a binding of its own excludes it.

Gradle substitutes the coordinate with the project in the included build. The consuming project
must also compile and run on Java 22 or later, for the reason in [Requirements](#requirements).

### Ingesting and querying in-process

The example opens a data directory, supplies three documents and queries them; then, as a second
run of the application would, opens the same directory again, finds the documents still there,
replaces one, erases another and queries what is left. It is not a sketch: the two methods are
`EmbeddedUsageExampleTest.ingestAndQuery` and `reopenAndErase` in `excalibur-integration`, which
compiles them against the current API and runs them on every build, against an in-process
stand-in for the embeddings endpoint. A test beside it compares the block below with those
methods, token for token, so neither can change without the other.

```java
import com.eonmux.excalibur.api.embedded.EmbeddedDocument;
import com.eonmux.excalibur.api.embedded.ErasureOutcome;
import com.eonmux.excalibur.api.embedded.ExcaliburEmbedded;
import com.eonmux.excalibur.api.embedded.SearchAnswer;
import com.eonmux.excalibur.api.embedded.SearchHit;
import com.eonmux.excalibur.api.embedded.StoredDocument;

import java.nio.file.Path;
import java.util.List;

static List<SearchHit> ingestAndQuery(Path dataDir, String embeddingEndpoint)
        throws Exception {
    // The same keys excalibur.properties takes, set in code. A local Ollama, vLLM or TGI
    // server needs no key; a hosted endpoint also takes excalibur.llm.api-key, and a model
    // other than the default takes excalibur.llm.embedding-model and its dimensions.
    try (ExcaliburEmbedded db = ExcaliburEmbedded.builder(dataDir)
            .property("excalibur.llm.embedding-base-url", embeddingEndpoint)
            .property("excalibur.llm.chat-enabled", "false")
            .open()) {
        // Chunked, embedded and indexed before supply returns; results name the chunk
        // that matched, "<sourceId>:<documentId>:chunk:<n>".
        db.supply("handbook", List.of(
            EmbeddedDocument.of("tiering.txt",
                "Cold segments are moved to cheaper disks by the tiering policy."),
            EmbeddedDocument.of("hnsw.txt",
                "The HNSW graph links every vector to its nearest neighbours."),
            EmbeddedDocument.of("backup.txt",
                "Backups copy the write log and the catalog to object storage.")));

        // Embedded by the node with the model the corpus was embedded with, and fused
        // with BM25 over the same chunks.
        SearchAnswer answer = db.query("which policy moves cold segments to cheaper disks", 3);
        answer.hits().forEach(hit ->
            System.out.println(hit.chunkId() + " -> " + hit.score() + ": " + hit.text()));
        return answer.hits();
    }
}

static SearchAnswer reopenAndErase(Path dataDir, String embeddingEndpoint) throws Exception {
    try (ExcaliburEmbedded db = ExcaliburEmbedded.builder(dataDir)
            .property("excalibur.llm.embedding-base-url", embeddingEndpoint)
            .property("excalibur.llm.chat-enabled", "false")
            .open()) {
        // What the last node supplied is still here: documents and their chunks.
        for (StoredDocument document : db.documents("handbook")) {
            System.out.println(document.documentId() + " " + document.chunkIds());
        }

        // Supplying a document id again replaces it; a query sees one version or the other.
        db.supply("handbook", List.of(EmbeddedDocument.of("tiering.txt",
            "Warm segments stay on fast disks until the tiering policy demotes them.")));

        // Gone from storage, from the lexical index and from the vectors.
        ErasureOutcome erased = db.erase("handbook", List.of("backup.txt"));
        System.out.println("erased " + erased.erasedDocumentIds());

        return db.query("when are warm segments demoted from fast disks", 3);
    }
}
```

What each call does:

- **`builder(dataDir)…open()`** opens the directory, creating it if it is missing, and starts the
  node's background workers. Configuration is layered as the server layers it: the built-in
  defaults, then a file given to `configFile(path)`, then `property`/`properties`, then the
  `EXCALIBUR_*` variables handed to `environment(map)`. The process environment is **not** read
  unless you pass it (`environment(System.getenv())`), so a library inside your application is not
  reconfigured by whatever the shell exported. Every value goes through the server's validation,
  and an invalid one fails `open()` with the message the server would log; an unknown key is
  logged as a warning, as on a node.
- **`supply(sourceId, documents)`** is `POST /v1/documents` in-process: each document is chunked,
  embedded and indexed, and the call returns once the documents are searchable. A document id
  supplied again replaces the previous version, the new one published before the old one's
  surplus is removed, so a query sees one or the other and never neither. The `SupplyOutcome`
  counts what was ingested and what failed. A run that fails outright - storage, the chunk index
  or the embedding endpoint failing underneath it - throws `SupplyFailedException`, a
  `RuntimeException` in `com.eonmux.excalibur.api.embedded`: the batch's outcome is not known, and
  supplying it again is the remedy. `EmbeddedDocument` is checked the way the HTTP route
  checks a posted document: an id, and content that is text (`text/plain` unless a content type
  is given). A source id a crawl was registered under in this directory is refused, because its
  documents belong to that crawl.
- **`query(text, topK)`** takes the route `POST /v1/query` takes on the same node, and
  `SearchAnswer.route()` says which: `HYBRID` (the vector and BM25 signals fused by reciprocal
  rank) on a node with an embedding endpoint and a chunk index and
  `excalibur.query.hybrid-retrieval` on; `VECTOR` with it off; `LEXICAL` on a node that does not
  embed (the embedding endpoint disabled, or left at the hosted default with no key), or when the
  vector half fails or runs out of time mid-query - except that with
  `excalibur.query.hybrid-retrieval` off no BM25 search runs beside the vector half, so only a
  failure starts one, and a vector half that runs out of time answers `VECTOR`, empty and
  `timedOut()`, as the route does. A node with
  neither signal refuses every query with `IllegalStateException`; `route()` on the node answers
  that before any query is made. The limits are the server's: `excalibur.api.max-query-chars`,
  `max-top-k` and `max-query-timeout-ms`, and `query(text, topK, timeout)` sets a budget below the
  default, and `query(text, topK, timeout, sourceIds)` searches only the documents of those
  sources, as `source_ids` does on the route — and refuses, with `IllegalArgumentException`, the
  lists the route refuses: empty, more than 1000 ids, or an id that is null, blank or longer than
  256 characters. Each `SearchHit` carries the chunk id, its score,
  the signals that found it and the chunk's text; `timedOut()` on the answer says the budget ran
  out and the hits are what was found before it did, and `degraded()` says the answer came from
  less than the node set out to use - a signal that failed and left the other to answer, a vector
  search that did not reach every segment, or a query expansion that fell back to the query as
  typed. It is measured against the node's own `route()`, so a BM25-only node answering from BM25
  is not degraded, where the route's `coverage.degraded` would be.
- **`fetch(chunkId)`** reads a chunk's text back. **`documents()`** and **`documents(sourceId)`**
  list what the node holds, with each document's chunk ids, length and indexing time, as
  `GET /v1/documents/list` does.
- **`erase(sourceId, documentIds)`** is `POST /v1/erasure` for named documents: nothing named is
  searchable once it returns, and the `ErasureOutcome` separates what was erased from what was
  not found. The space is reclaimed by the compaction policy, as on a node.
- **`eraseSource(sourceId)`** is the same route's `"scope": "source"`: everything the node holds
  under the source, for a caller with no list of its documents. A crawl a served node registered
  under that id in this directory is deregistered first, so serving the directory again does not
  crawl the documents back, and `sourceDeregistered()` says whether there was one; a failure to
  drop it is an `IOException` with nothing erased. Unlike the route it is not a batch of 1000 -
  the bound is there to keep one HTTP caller from holding the mutate budget - so one call
  reaches every document held when it begins, and `documentsRemaining()` counts any supplied
  under the source while it ran.
- **`close()`** runs the server's shutdown sequence, bounded by
  `excalibur.api.shutdown-timeout-seconds`: ingestion and queries drained, background work
  stopped, the chunk index and the document registry persisted, the storage engine closed. It is
  idempotent, and every other method refuses once it has begun. Everything supplied before it is
  there the next time the directory is opened, embedded or served.

All of these may be called from any number of threads at once. Supplying two batches under one
source id at the same time is refused by the second, as the HTTP route refuses it.

What an embedded node leaves out, because it lives around the HTTP surface rather than in the
node: crawl registration and re-indexing on request, relevancy scoring by the chat model, the
query result cache, pagination and explanations. A search's own settings are fewer than the
route's too. Every hit carries its chunk's whole text - there is no `include_text` to turn it
off, no `snippet` window and no clipping to `excalibur.api.max-result-text-chars`. The similarity
floor is the node's `excalibur.query.threshold`, set with `property(...)`, for every search, not
one a call sets. And a `SearchAnswer` reports its route, `timedOut()` and `degraded()`, not the
per-segment `coverage` or the `result_total` the route reports. The knowledge graph is not built in-process:
`open()` refuses `excalibur.graph.extraction-enabled=true`, and a directory's graph is built and
queried by serving it. Erasing a document in-process therefore withdraws nothing from a graph a
served node built over the same directory; erase through the HTTP API where a graph is in use.

### Remember when embedding

- **One node per data directory.** An embedded node claims its directory with the same lock a
  server takes (`.excalibur-lock`), so a server, another embedded node - in this process or
  another - or an `excalibur-fsck --repair` or `excalibur-backup restore` on it is refused with a
  `DataDirectoryInUseException`, an `IOException` in `com.eonmux.excalibur.api.embedded` whose
  `holderDescription()` and `holderPid()` say what the holder recorded about itself. `close()` gives the claim back once the node
  has shut down cleanly, so the directory can be opened again in the same process; a shutdown that
  left work running keeps it claimed until the process exits.
- **Call `ExcaliburEmbedded.prepare()` first if your application starts threads that might reach
  `java.lang.foreign` before the node is opened.** Two threads reaching it for the first time at
  the same instant deadlock the JVM inside the JDK's own class-initialization monitors, and a
  thread waiting on one of those cannot be interrupted, so nothing times out and the process hangs
  rather than fails. `open()` makes the same call before the node starts any thread, so an
  application whose first use of the library is opening a node needs nothing else. The call is
  idempotent and costs about 34ms once.
- Always pass the `--enable-native-access=ALL-UNNAMED --add-modules=jdk.incubator.vector` JVM
  flags. Without the first the JVM warns at the storage engine's first native call; without the
  second the SIMD distance kernels fall back to scalar arithmetic silently.
- The embedding model, its width and the distance metric are properties of the corpus: open a
  directory with the model its documents were embedded with, every time. A different model's
  vectors are not comparable with the stored ones, so a model change means re-supplying the
  documents, or re-indexing the directory through a served node.
- HNSW graphs cap at `Integer.MAX_VALUE` nodes per segment.

---

## Further Reading

- [README.md](README.md) — architecture overview, module breakdown, benchmark list, Quick Start
- `excalibur.properties.example` — the tracked configuration template, annotated key by key. The
  working copy `excalibur.properties` is gitignored, because it is the file a key ends up in
- `excalibur-integration/src/test/java/` — end-to-end examples (ColdStart, LiveIndexing, RollingReindex, etc.)
