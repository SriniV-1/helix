# Helix — NASDAQ ITCH 5.0 Feed Handler & Matching Engine

Zero-allocation Java engine that decodes NASDAQ TotalView-ITCH 5.0, rebuilds full
price-time-priority order books from a memory-mapped capture, and matches inbound
aggressive orders against the resting book. Built for throughput and steady-state
allocation-freedom on the hot path.

**Live demo:** https://sriniv-1.github.io/helix/ — the matching engine running in
your browser (a faithful JS port of the crossing logic) with a live order book,
time & sales tape, and interactive order entry.

## What it does

- **Flyweight ITCH decoder** (`itch/ItchParser`) reads messages in place out of a
  `DirectBuffer` and dispatches primitive fields to a listener — no per-message
  objects. Stock symbols are packed into a `long` rather than interned as strings.
- **Price-time-priority order books** (`book/`) with pooled, recycled orders and
  price levels held in intrusive FIFO queues, so add/cancel/execute/delete/replace
  are O(1) pointer swaps against Agrona primitive-keyed maps.
- **Continuous matching engine** (`book/MatchingEngine`) crosses inbound aggressive
  orders against the resting book in strict price-time priority — lowest ask / highest
  bid first, oldest order first within a level — with partial fills, multi-level
  sweeps, resting residual for limits, and market orders that take available liquidity.
- **Memory-mapped replay** (`io/ItchFileReader`) maps a length-framed capture once
  and drives the decoder straight over the mapping.
- **Synthetic capture generator** (`io/SyntheticCapture`) produces a structurally
  valid ITCH stream so the engine runs and benchmarks without NASDAQ's licensed
  historical data.

## Historical performance

These measurements predate the synthetic order-lifecycle correction. The revised
generator tracks remaining shares for every live order and retires fully executed
references. The same seed can now produce a different workload. The single-core
JMH numbers used a warm JVM on Apple Silicon with JDK 24.

| Path | Result |
| --- | --- |
| ITCH decode only (to counting sink) | **~57M messages/sec** (11.4 ops/s × 5M) |
| Decode + full order-book rebuild, 1 thread | **~4.5M messages/sec** (0.9 ops/s × 5M) |
| Decode + rebuild, 4-shard sharded replay | **11-16M messages/sec** across runs (2.5-3.4× its own 1-thread run, not JMH) |
| Book op, add+delete pair | p50 **83 ns**, p99 **625 ns** (SampleTime); avg 84 ns (AverageTime) |

The sharded pipeline (`engine/ShardedReplay`) partitions books across worker
threads by stock-locate id. `ShardedReplay captures/synthetic.itch 8` on 5M
messages, 8-core machine, range over five runs: 1 thread 4.4-5.1M/sec, 2 shards
8.8-9.8M, 4 shards 11.5-16.4M, 8 shards 10.7-12.8M. Going past 4 shards gains
little, since 8 workers plus the reader oversubscribe the cores.

### Repeat the measurements on a fresh capture

Run `./gradlew -q replayProfile` with Java 21 or manually dispatch
[Replay correctness](.github/workflows/replay.yml). After the tests pass, the
profile job on pull requests and manual runs uploads the Git revision, runner CPU, memory, Java version and raw
repetitions as `replay-profile`. Hosted runner timings depend on CPU contention.

Each workload uses seed 42, 128 symbols and 512,000 frames. The first is uniform.
The second assigns 90% of symbol draws to locate 1. The report includes the
observed count. The same bytes drive three warmups and five recorded repetitions
of each path. Generation, disk reads, initial pool allocation and thread creation
are outside the timers.

- Decode dispatches to a counting listener.
- Inline rebuild decodes and mutates books on the calling thread.
- Sharded replay includes routing, four workers and shutdown.
- The closed-loop burst run sends 512 frames, waits for all four workers to
  apply them and repeats 1,000 times. It reports throughput and nearest-rank
  p95, p99 and maximum time per **burst**, in nanoseconds. This measures batch
  completion. Individual message delays and sustained open-loop overload
  require separate experiments.

The synthetic workload tests engine behavior. It provides no evidence of
trading profitability.

Shutdown correctness: a worker that observes its stop flag while its ring still
holds messages must drain the ring before exiting, or those messages are lost
silently. One 4 MiB shard ring holds 87,381 add-order messages. The capacity
varies with the message mix. `ShardWorkerShutdownTest` pins both the add-only
occupancy and the drain. Its wrap regression leaves 16 bytes at the end of a
1 KiB ring. A read can consume only padding, report zero and leave a valid add at
index zero. The worker now drains through the producer's final position.

## Allocation

`AllocationProfile` (in `engine/`) proves the steady-state hot path allocates
nothing, two independent ways: exact HotSpot per-thread accounting
(`ThreadMXBean.getThreadAllocatedBytes`) reports **0 bytes/message** on decode and
**0 bytes/op** on book churn after warmup, cross-checked by a **Java Flight Recorder**
`ObjectAllocationSample` recording that finds zero samples attributed to engine
code. It writes `captures/alloc.jfr` for inspection.

```bash
./gradlew -q compileJava
CP="build/classes/java/main:$(find ~/.gradle -name 'agrona-*.jar' | head -1)"
java -cp "$CP" dev.srini.helix.engine.AllocationProfile
```

## Correctness

Pull requests run `./gradlew test` on Java 21. To run just the replay checks, use
`./gradlew test --tests 'dev.srini.helix.engine.*'`.

`ShardedParityTest` independently reads framed bytes with `ByteBuffer` and
tracks live orders in insertion order. It compares the real sharded pipeline
with this model every 1,021 frames and after shutdown. The producer signals
shutdown immediately after sending the final batch. The test covers one, two
and four shards, uniform and 90%
hot-symbol streams, and an eight-event FIFO fixture. It compares the instrument
set, best prices, all levels, aggregates, per-order quantities, FIFO references
and per-symbol execution records. These fills come from ITCH execution messages.
Aggressive order matching is tested separately. On a mismatch, the failing
input prefix is saved under `build/replay-failures/` and uploaded alongside
the JUnit reports. The filename records the seed or scenario, shard count and
frame number. `SyntheticLifecycleTest` also checks 10,000 frames on one symbol.

`OrderBookTest` pins price-time-priority semantics — FIFO time priority within a
level, partial vs. full execution, best-bid/ask promotion on level collapse, and
replace losing time priority. `MatchingEngineTest` pins the crossing rules: price then time priority,
partial fills, multi-level sweeps, resting residual, market-order behavior, and
trades printing at the passive price. `ParserRoundTripTest` proves the wire format
is symmetric: every field `ItchWriter` emits decodes back identically through
`ItchParser`.

## Build & run

```bash
./gradlew test                 # correctness
./gradlew jmh                  # benchmarks

# generate a capture and replay it end to end
./gradlew -q compileJava
CP="build/classes/java/main:$(find ~/.gradle -name 'agrona-*.jar' | head -1)"
java -cp "$CP" dev.srini.helix.io.SyntheticCapture captures/day.itch 500 5000000
java -cp "$CP" dev.srini.helix.engine.Replay captures/day.itch
```

## Layout

```
itch/    ItchParser, ItchListener        — zero-alloc ITCH 5.0 decoder
book/    OrderBook, PriceLevel, Order, Pool, BookManager, MatchingEngine
         PriceLadder                     — evaluated array-backed level store
io/      ItchFileReader, ItchWriter, SyntheticCapture
engine/  Replay, ShardedReplay,          — single- and multi-threaded drivers
         ReplayProfile,                  — warmed repetitions and burst timing
         AllocationProfile,              — JFR / exact allocation check
         DemoServer                      — HTTP/JSON API + serves the demo page
docs/    index.html                      — demo UI (connected to engine, or JS fallback)
```

## Live demo — connected to the real engine

The demo page has two modes. On GitHub Pages (static hosting) it runs a faithful
JS port of the matching engine in the browser. When it can reach the Java
**`DemoServer`**, the order book, the live flow, and the Buy/Sell panel are driven
by the real `OrderBook` + `MatchingEngine` in the JVM — the page auto-detects
which and shows a "Java engine" / "Simulated" badge.

Run it connected, locally:

```bash
./gradlew demoServer          # http://localhost:8080 — Buy/Sell hits the real engine
```

Deploy it connected (frontend and engine are hosted separately):

- **Frontend → Vercel.** `vercel.json` serves `docs/` as a static site. Set the
  engine URL by editing `window.HELIX_API` in `docs/index.html` (or append
  `?api=https://your-engine.example.com` to the URL).
- **Engine → a container host** (Fly.io / Render / Railway / Cloud Run — Vercel
  can't host it because it's a long-running, stateful process). Build the
  included `Dockerfile`; the server listens on `$PORT` and has CORS enabled.

```bash
docker build -t helix . && docker run -p 8080:8080 helix
```

If no engine is reachable, the page falls back to the in-browser simulation, so
the public deploy always works.

## Engineering notes

**Array-backed price ladder — evaluated, not adopted.** `PriceLadder` stores
levels in a windowed contiguous array indexed by tick offset, so level lookup is
one array read and next-best on collapse is a short cache-friendly walk, with a
hash-map fallback for out-of-window/unaligned prices. Benchmarked head to head
against the hash-map book: it **halved single-book add/cancel p50 (83 ns → 42 ns)**
but did **not** win the full 500-book replay — one sparse array per side per book
adds enough cache pressure that end-to-end throughput came in at/below the hash-map
book (~4.5M vs ~5.0M msgs/sec), and no single window size won both the deep-single-book
and many-shallow-book cases. The hash-map book stays in production; `PriceLadder`
and its tests are kept to document the tradeoff rather than hide it.

## Roadmap

- Adaptive per-book store: hash-map by default, promote a hot instrument to a
  ladder once its depth justifies the array.
- Real ITCH capture ingestion path alongside the synthetic generator.
- Pin worker threads to cores and split the reader across NUMA nodes.
