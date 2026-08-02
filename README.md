# adaptive-concurrency-limiter

A client-side congestion controller for a slow, rate-limited third-party API — the kind of
dependency you don't own, can't fix, and can't take down.

Instead of configuring how many concurrent requests to allow, it **discovers** the number at
runtime from measured latency, and refuses work that provably cannot meet its deadline before that
work consumes a downstream slot. It ships with a benchmark harness that measures it against the two
things a Quarkus service would normally reach for: a fixed connection pool, and SmallRye
`@Bulkhead`.

Java 21 · Quarkus 3.15 · no external infrastructure · `mvn verify` in ~47s

---

## The problem

A fixed concurrency limit is a guess about someone else's system, frozen at deploy time.

Pick it too low and you leave throughput on the table. Pick it too high and you drive the
dependency past the point where it degrades — and because most services don't reject excess work,
they just get *slower*, nothing tells you to stop. Every extra request makes every in-flight
request slower, including its own.

The number is usually chosen by load-testing against a healthy dependency and writing the winner
into a config file. It is correct until the dependency changes, and **nothing announces when that
happens.**

The simulated downstream here has capacity 40 and a 40ms median service time. By Little's Law that
sets the threshold everything is measured against:

```
40 concurrent ÷ 0.040s = 1000 requests/second before queueing begins
```

---

## Headline result

`capacity-loss`: 600 rps against that downstream — comfortably inside capacity — until at t=20s it
silently loses 75% of it and saturates at 250 rps instead of 1000. No error, no 503, no signal of
any kind. The only evidence available to the client is that responses got slower.

| strategy | goodput/s | p99 | wasted work |
|---|--:|--:|--:|
| `fixed-pool(40)` | 222 | 1248ms | 6.3% |
| `@Bulkhead(40)` | 232 | 1000ms | 4.9% |
| `adaptive/gradient` | **345** | **238ms** | **0.4%** |

**+55% goodput, p99 5.2× lower, wasted work 16× lower** than a fixed pool tuned for the healthy
downstream.

And in sustained overload the gradient controller settled at a limit of **43–47 against a true
capacity of 40** — it found the right number on its own, from latency alone.

> Goodput means answers delivered *before their deadline*. A response that arrives after the caller
> gave up is not a success; counting it is how a system reports 99% success while its users see
> timeouts.

---

## Running it

```bash
# 72 tests, no Docker, no external services
mvn verify

# start the benchmark service
mvn package
java -jar target/quarkus-app/quarkus-run.jar

# run one scenario (~2.5 min) or the full sweep (~9 min)
curl -X POST localhost:8080/bench/run/capacity-loss
curl -X POST localhost:8080/bench/run

# watch the limit adapt live while a run is in progress
curl -s localhost:8080/q/metrics | grep limiter_
```

The endpoints emit markdown. **Every number in this README is pasted unedited from that output** —
the tables below are literally what the command prints. Numbers that need retyping are numbers that
drift from what the code does.

---

## What's in here

```
limit/       LimitAlgorithm · FixedLimit · AimdLimit · GradientLimit
             AdmissionController — the gate: deadline check, then capacity
             LatencySampler — lock-free HdrHistogram, percentiles as a published snapshot
downstream/  SimulatedDownstream — quadratic capacity cliff, token bucket, mid-run degradation
client/      AdaptiveGdsClient · FixedSemaphoreGdsClient · BulkheadGdsClient
bench/       LoadGenerator (open-model Poisson) · ScenarioRunner · ResultsTable
api/         BenchResource · LiveMetrics
```

Start with [`AdmissionController`](src/main/java/adaptivelimiter/limit/AdmissionController.java)
and [`GradientLimit`](src/main/java/adaptivelimiter/limit/GradientLimit.java).

---

## Design decisions

### The limit is steered by latency, not by failures

`AimdLimit` is TCP Reno's rule: climb by one permit per round trip, cut multiplicatively on a drop.
It only learns from things that already went wrong. By the time requests are failing, the
dependency is saturated and callers have already paid.

`GradientLimit` steers on queueing delay instead. If a downstream serves requests in `rttNoLoad`
when unqueued, then a current round-trip of `rtt` means roughly `rtt / rttNoLoad` of that time was
spent waiting behind other work:

```
gradient  = rttNoLoad / rtt          → 1.0 when idle, falling as a queue forms
newLimit  = limit × gradient + √limit
```

The `√limit` term is not decoration. A pure multiplicative rule can only ever shrink — at gradient
1.0 the limit is unchanged — so the square root is a deliberate allowance for a small standing
queue, and it is the only thing that lets the limit probe upward. It grows sublinearly so the queue
can't scale with the window.

The `overload` results below show the difference concretely: AIMD, with no drops to learn from,
parks at roughly twice the downstream's capacity. The gradient controller finds 43–47.

### The deadline is checked before capacity

This ordering is the whole point of the component.

Under overload the scarce resource is downstream slots. The worst possible use of one is a request
that will miss its deadline anyway — the caller has already given up, the response is discarded,
and a request that *could* have succeeded was turned away to make room for it. That is the dead-work
failure mode where a system runs at 100% utilisation while its useful output falls to nearly zero.

Checking the deadline first means capacity is only ever spent on work that can still be useful. In
`capacity-loss` this is the difference between 6.3% and 0.4% wasted work.

### There is no queue

A request that can't be admitted now is rejected now.

A bounded wait queue doesn't remove an overload, it converts it into latency: callers sit in the
queue burning their timeout budget and arrive at the downstream having already spent most of their
time waiting for permission to start. It also **corrupts the signal the controller runs on** — time
spent queued is indistinguishable from downstream slowness in the RTT measurement.

That is exactly what the `fixed-pool` baseline does, and why its p99 in `capacity-loss` is 1248ms
against a 500ms deadline. Note `@Bulkhead` is the better-behaved baseline here: applied to a
synchronous method it rejects immediately rather than queueing.

### A 429 is not a congestion signal

Rate-limit rejections are released with [`Permit.ignore()`](src/main/java/adaptivelimiter/limit/Permit.java),
feeding the controller nothing at all.

HTTP 429 means "you are sending too many requests **per second**" — a statement about rate, not
about queueing. Feeding it in as a drop makes a concurrency controller shrink its window in response
to something a smaller window cannot fix: requests keep arriving at the same rate, so the rejections
simply move from the server to the client while goodput falls.

I found this by measurement, not by reasoning — the first working version treated 429s as drops,
both adaptive strategies collapsed to their floor, and they scored *worse* than the baselines.
Rate limits need a rate limiter; concurrency limits answer a different question.

### Shedding estimates with p95

`LatencySampler.ShedPercentile` picks which percentile counts as "how long this call will take". It
is a real tradeoff:

- **p50** is optimistic — half of all admitted calls take longer than the estimate, so requests get
  admitted that go on to miss their deadline anyway, wasting the slot.
- **p99** is conservative — almost everything admitted makes it, but requests get shed that would
  comfortably have succeeded.

p95 is the default because under overload, wasting a downstream slot costs more than turning away a
request that had little margin. Under light load it barely matters, which the `steady` scenario
confirms.

### Cold start admits

With no samples there is no basis to predict service time, and only admitted requests produce
samples. Refusing on an unknown estimate would mean never admitting anything. An *already-expired*
deadline still sheds, though — that needs no estimate.

### Per-instance vs global limits

This controller is per-instance, which is the honest answer for most services but not a free one.

Run N replicas and the effective concurrency against the shared dependency is N × limit. Each
instance independently concludes the downstream is healthy, and the downstream sees the sum. A
single global limit fixes the arithmetic but puts a coordination round-trip on the hot path of every
request — which is a worse trade than it sounds, because you have now made a shared store a hard
dependency of the thing whose job is surviving dependency failure.

The usual answer is per-instance adaptive limits plus a coarse shared budget: local control reacts
in milliseconds, the shared budget bounds the aggregate. Building that properly is its own project,
and it's the fourth in this series.

### What breaks at 10×

- **Single downstream.** One `AdmissionController` per dependency is right; one shared across
  several is not — a slow dependency would throttle a fast one. Partition per downstream.
- **Uniform request cost.** The controller counts requests, not work. If one request costs 100× the
  next, a permit stops being a meaningful unit and the limit should be denominated in something
  closer to actual cost.
- **`synchronized onSample`.** Fine at thousands of samples/sec; at hundreds of thousands the
  monitor becomes the contention point and the window accumulator needs sharding.
- **No circuit breaking.** The floor is a minimum limit, not zero. A downstream that is fully down
  should be cut off entirely, not probed at 4 concurrent forever.

---

## Full results

Intel Xeon @ 2.10GHz, **4 vCPU**, Java 21.0.10, Quarkus 3.15.1. Single run each — read these as
indicative of behaviour, not as precise benchmarks. See [caveats](#measurement-caveats).

### `steady` — 600 rps, inside capacity

The control. Every strategy should look identical here, and that is the point: the question worth
asking of adaptive machinery is what it costs when nothing is wrong.

| strategy | goodput/s | p50 ms | p99 ms | p99.9 ms | shed % | wasted % | limit range |
|---|--:|--:|--:|--:|--:|--:|--:|
| `fixed-pool(40)` | 596 | 40 | 89 | 121 | 0.0% | 0.0% | 40–40 |
| `@Bulkhead(40)` | 594 | 40 | 89 | 121 | 0.2% | 0.0% | 40–40 |
| `adaptive/aimd` | 596 | 40 | 89 | 121 | 0.0% | 0.0% | 62–75 |
| `adaptive/gradient` | 596 | 40 | 89 | 121 | 0.0% | 0.0% | 39–78 |

Answer: nothing. Identical goodput and identical latency to two decimal places of usefulness.

### `overload` — 1600 rps, 60% beyond capacity

| strategy | goodput/s | p50 ms | p99 ms | p99.9 ms | shed % | wasted % | limit range |
|---|--:|--:|--:|--:|--:|--:|--:|
| `fixed-pool(40)` | **926** | 289 | 338 | 368 | 41.2% | 0.0% | 40–40 |
| `@Bulkhead(40)` | 895 | 40 | 91 | 340 | 43.7% | 0.0% | 40–40 |
| `adaptive/aimd` | 450 | 170 | 404 | 500 | 71.4% | 0.0% | 71–94 |
| `adaptive/gradient` | 854 | 48 | 108 | 144 | 46.2% | 0.0% | **43–47** |

**The fixed pool wins goodput here, and that result stays in.** 926 vs 854 — about 8% — because the
downstream never changes and the pool was tuned for exactly this. That is the honest boundary of
the technique: when a dependency's capacity is static and you tuned it correctly, a fixed limit is
optimal and adaptation can only cost you.

What adaptation buys instead is latency: p50 **289ms → 48ms**, p99 **338ms → 108ms**. The fixed
pool achieves its throughput by keeping a full queue at all times, and every caller pays for it.

AIMD does badly. With nothing dropping it has no feedback at all, so it climbs until its saturation
gate stops it — at roughly twice the downstream's capacity. This is the weakness the gradient
controller exists to fix, and it's why both are in the repo.

### `capacity-loss` — 600 rps, downstream silently loses 75% of capacity at t=20s

| strategy | goodput/s | p50 ms | p99 ms | p99.9 ms | shed % | wasted % | limit range |
|---|--:|--:|--:|--:|--:|--:|--:|
| `fixed-pool(40)` | 222 | 43 | 1248 | 1251 | 55.8% | 6.3% | 40–40 |
| `@Bulkhead(40)` | 232 | 43 | 1000 | 1000 | 56.0% | 4.9% | 40–40 |
| `adaptive/aimd` | 289 | 46 | 498 | 500 | 51.3% | 0.5% | 4–73 |
| `adaptive/gradient` | **345** | 44 | **238** | 500 | 42.5% | **0.4%** | 11–72 |

The realistic scenario, and the one a fixed limit cannot survive: the pool size that was correct at
deploy time is now four times too large. Both baselines keep 40 requests in flight against a
downstream that can now serve 10, so latency runs past the deadline and their answers stop being
worth anything — 1365 and 1014 late responses respectively, versus 0 for the gradient controller.

---

## Measurement caveats

**The load generator fell behind on two of three scenarios** — 311ms on `overload`, 153ms on
`capacity-loss`. The harness measures and reports its own scheduling lag, and prints a warning above
that threshold, because a benchmark that can't tell you when it was the bottleneck isn't
measurement, it's decoration.

What this means for the numbers:

- 4 vCPU is not enough to source 1600 rps *and* run the system under test in the same JVM. The
  `overload` absolute latencies are the least trustworthy figures here.
- Deadlines are anchored to an arrival's **scheduled** time, not the time the generator actually
  got to it. So lag eats a request's budget before it starts, which penalises **deadline-aware
  strategies specifically**. The adaptive results are therefore conservative rather than flattered.
- Relative comparison between strategies survives this. Absolute latency numbers do not — don't
  quote them as p99 figures for anything.

**The simulation is kind to the baselines.** On a client timeout the simulated server stops working;
a real server keeps burning capacity on a response nobody will read. Modelling it accurately would
make the fixed-limit strategies look *worse*, not better.

**Single run per cell, one machine.** No repetitions, no confidence intervals. Differences of a few
percent here are noise; the 55% and 5× differences are not.

---

## Six bugs, found by running it rather than reading it

Every one of these was invisible in code review and obvious within one benchmark run. This is the
part of the project I'd actually want to talk about.

| # | Symptom | Diagnosis | Fix |
|---|---|---|---|
| 1 | `GradientLimit` stuck at exactly 5 forever | Limit held as an `int`. The probe term at limit 5 is `0.2 × √5 = 0.45`, which rounds straight back to 5 — every sub-1.0 increment silently discarded | Carry the limit as a `double`, round only on read |
| 2 | AIMD spiking to 283, timeout storm, collapse to floor, repeat | Incremented +1 per **response** instead of per **round trip** — at 1600 rps that's ~900 permits/sec, so growth tracked traffic volume rather than feedback latency | TCP's actual rule: `limit += 1/limit` per response |
| 3 | Gradient sitting at 2× capacity reporting a healthy gradient | The no-load baseline drifted up 1%/window = 10%/sec, so under sustained load the reference converged onto the *congested* latency within seconds and congestion became the new normal | Slow the drift to 0.05%/window |
| 4 | 29% of requests rejected at 40% utilisation | The simulated rate limiter had no burst credit, making it a *spacing* limiter. Under Poisson arrivals the fraction of gaps shorter than the interval is `1 − e^(−λT)` — 33% at these parameters, matching the observed 29% | Give the token bucket 50 requests of burst |
| 5 | Expired deadlines admitted on cold start | The no-samples escape hatch was checked *before* the remaining-budget check, so an already-dead request sailed through whenever the sampler was empty | Check expiry first; it needs no estimate |
| 6 | Unknown scenario name returned 500 | A mistyped path parameter reported as a server fault sends the reader debugging the wrong system | 404, pointing at `GET /bench/scenarios` |

Bugs 1–4 came out of the first end-to-end run; 5 and 6 surfaced while writing tests. Each has a
named regression test in the suite.

One test was wrong rather than the code: an assertion checked for `limiter_limit` in the Prometheus
scrape, but Micrometer **omits NaN gauges** — and NaN-when-idle is correct here, since `0` is a real
limit value that would read as "the limiter is blocking everything". The behaviour stayed and the
assertion moved to `MeterRegistry`.

---

## Limitations

- **The downstream is simulated.** Deliberately — benchmarking a controller against a real
  third-party API is neither reproducible nor ethical, since it means intentionally overloading
  someone else's system. But a simulation is a model, and its cliff exponent and latency
  distribution are assumptions, not measurements.
- **Gradient tuning is empirical.** The smoothing factor, window length and baseline drift rate were
  chosen by measurement on this workload. They are not derived, and there is no reason to think
  they transfer unchanged to a different latency profile.
- **No jitter, no retry, no circuit breaker.** All of which interact with concurrency limiting in
  ways this project doesn't explore. Retries in particular are dangerous here: they amplify load
  exactly when the controller is trying to reduce it.
- **Not extracted as a library.** The interfaces are clean enough to lift out, but it is a
  demonstration, not a dependency. For production use, look at
  [Netflix concurrency-limits](https://github.com/Netflix/concurrency-limits), whose Gradient
  algorithm this borrows from.

---

## License

MIT — see [LICENSE](LICENSE).
