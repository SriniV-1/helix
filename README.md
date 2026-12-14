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

## Measured performance

JMH, warm JVM, single core (Apple Silicon, JDK 24). Reproduce with `./gradlew jmh`.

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
little, since 8 workers plus the reader oversubscribe the cores. At the 4-shard
rate a full ITCH trading day (~230M messages) rebuilds in roughly 14-20 seconds.

Shutdown correctness: a worker that observes its stop flag while its ring still
holds messages must drain the ring before exiting, or those messages are lost
silently. One 4 MiB shard ring holds 87,381 add-order messages, so that is the
worst case a single shard can drop. `ShardWorkerShutdownTest` pins both the
occupancy and the drain; every case in it fails if the drain loop is removed.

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

`OrderBookTest` pins price-time-priority semantics — FIFO time priority within a
level, partial vs. full execution, best-bid/ask promotion on level collapse, and
replace losing time priority — and is the reference the replay path is checked
against. `MatchingEngineTest` pins the crossing rules: price then time priority,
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
