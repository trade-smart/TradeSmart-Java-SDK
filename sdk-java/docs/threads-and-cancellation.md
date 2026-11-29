# Threads and cancellation

How the SDK behaves when you interrupt a thread or cancel a future, which threads run your code, and
which threads the SDK creates. The rule that matters most: **an order whose request may already have
left is never sent again, and you are told its outcome is unknown.** The snippets use the imports of
the [guide's introduction](README.md#about-the-code-on-these-pages).

## Both clients are thread-safe

One `TradeSmart` or `AsyncTradeSmart` may be shared by every thread of an application. Its rate
limits and its connection limit are shared by those threads too, which is what you want: create one
client per account and process, not one per thread. The SDK holds no lock across network I/O, so
the blocking client works well from **virtual threads** (Java 21 and later): a waiting call never
pins its carrier thread.

## Interrupting the blocking client

`TradeSmart`'s calls respond to `Thread.interrupt()` (which includes `Future.cancel(true)` on a task
you submitted to your own executor). What happens depends on how far the call got:

| When the interrupt arrives | What was sent | What you get |
| --- | --- | --- |
| **Before** the request was handed to the HTTP client (validation, the rate-limit wait, the wait for a free connection) | nothing | `CancellationException`; an order call logs **no** outcome line |
| **After** sending started, on a state-changing call | maybe everything | `CancellationException`; the outcome line is `unknown` with the WARNING `PlaceOrder: outcome unknown - check orders()` (GTT and OCO writes: `pending_gtts()`); the request is never resent |
| After sending started, on a read | maybe | `CancellationException`; the read is not retried |

In every case the exception is the standard `java.util.concurrent.CancellationException`
(unchecked), not an SDK exception, and **the thread's interrupt flag is still set** afterwards, so
your own code sees the interruption too. After an interrupt on an order call, treat the order as
unknown: look for its tag in `orders()` (a GTT or OCO write: in `pendingGtts()`, and an OCO by its
symbol, quantity and triggers too, since OCO list rows may not return the tag) before sending
anything again ([Orders: recovery](orders.md#recovery-tag-every-order-never-resend-blindly)).

```java
ExecutorService pool = Executors.newSingleThreadExecutor();
Future<List<Order>> task = pool.submit(() -> client.orders());
try {
  System.out.println(task.get(5, TimeUnit.SECONDS).size());
} catch (TimeoutException e) {
  task.cancel(true); // interrupts the call: a read, so nothing is at risk
} finally {
  pool.shutdown();
}
```

## Cancelling an `AsyncTradeSmart` future

Every `AsyncTradeSmart` call returns a `CompletableFuture`. `future.cancel(...)` follows the same two
cases: before the request was handed over nothing is sent; after that point the SDK cancels the
in-flight exchange, an order call logs `unknown` with the WARNING, and the request is never resent.
**Completing the future yourself counts as a cancellation**, so `orTimeout` is the simplest way to
bound a call:

```java
CompletableFuture<List<Position>> positions =
    asyncClient.positions().orTimeout(5, TimeUnit.SECONDS);
positions
    .thenAccept(list -> System.out.println(list.size()))
    .exceptionally(
        error -> {
          System.err.println("no positions: " + error);
          return null;
        })
    .join();
```

`future.get(timeout)` and `join()` only stop **your** wait: the call itself carries on. Use
`cancel(...)` or `orTimeout` to stop it.

A failed future's cause is the same SDK exception the blocking call would throw. A validation error
fails the future too; no async method throws it directly.

## Sliced orders

`placeSlicedOrder` sends its slices one after another. On `TradeSmart`, interrupting the calling
thread **stops further slices**. No result object is returned then: the `CancellationException`
passes through with a **suppressed** `TradeSmartException` note (`e.getSuppressed()`) that lists the
order ids placed so far and the unsent quantity. If the interrupt came while a slice was being sent,
that slice's outcome is unknown, as above.

On `AsyncTradeSmart`, `cancel(true)` or `orTimeout` on the future returned by `placeSlicedOrder`
(not on a stage derived from it) also **stops further slices**. It completes that future at once
with your own exception (`CancellationException` or `TimeoutException`), which carries no order
ids. The order-id note goes only to the stopped run, and its WARN summary line on
`tradesmart.orders` gives counts and quantities only. A slice that was being sent at that moment may
still be placed (its outcome line is `accepted` or `unknown`; it is never resent), so check
`orders()` (every slice carries your `tag`) before sending anything again.

On the async client one sliced order holds one SDK thread for its whole run.

## Script-master downloads

`orTimeout` or `cancel(true)` on the future of `AsyncTradeSmart.instruments()` or
`downloadInstruments()` interrupts the download; a download changes nothing, so this is always safe.

## Which thread runs your code

- **Blocking client:** your own thread, always.
- **Async client:** futures are completed on the client's own daemon threads,
  `tradesmart-async-N`, never on the HTTP client's. Standard `CompletableFuture` rules then apply: a
  plain dependent stage (`thenApply`, `thenAccept`) runs on that SDK thread, or on your thread when
  the future is already complete; `thenApplyAsync(...)` without an executor runs on
  `ForkJoinPool.commonPool()`. **For blocking work in a stage pass your own executor**
  (`thenApplyAsync(fn, myExecutor)`). The pool grows as needed. A single REST call waiting for the
  rate limiter or for its retry back-off holds no thread: it waits on a timer (`tradesmart-timer-N`)
  and then goes on on an SDK thread, so a burst of `quote` calls costs no thread per waiting call
  ([Timeouts](timeouts.md)). Five methods still run as blocking work on a `tradesmart-async-N`
  thread: `placeSlicedOrder`, `optionGreeks`, `buildup`, `instruments` and `downloadInstruments`.
  Their rate-limit and back-off waits park that thread, as on the blocking client.
- **`TradeSmartStream`:** every listener method runs on one daemon thread, `tradesmart-callbacks`,
  one at a time, and so does a live option chain's `onUpdate`. Automatic recentres run on
  `tradesmart-chains`.
- **`AsyncTradeSmartStream`:** `onMessage` runs on `tradesmart-callbacks`; `onStateChange` runs on a
  second daemon thread of its own (also named `tradesmart-callbacks`); the futures and the
  `messages()` signals complete on the stream's `tradesmart-async` threads.
  A live option chain's `onUpdate` (and the call to `onUpdateAsync`) runs on
  `tradesmart-chain-callbacks`, one at a time; its automatic recentres on `tradesmart-chains`.

A stream callback that interrupts its own thread does not stop delivery: the SDK clears the flag
after the message and logs one WARNING.

## Streams: stopping and closing

- `TradeSmartStream.stop()` waits up to 5 seconds for the stream and its callback thread. A callback
  still running then is not interrupted (it may finish after `stop()` returns; its thread is a
  daemon). Called inside a callback, `stop()` only requests the shutdown and returns at once.
  `runForever()` inside a callback throws `IllegalStateException`.
- `AsyncTradeSmartStream.close()` gives a running `onMessage` (or the stage it returned) **2
  seconds**; after that, the running state callbacks and its live option chains' running callbacks
  share one more **2-second** wait. It gives up on whatever is still running with one WARNING per
  kind (`onMessage`, state callbacks, chain callbacks) and interrupts a still-running `onMessage`.
  A stage that is given up on is abandoned, not cancelled. Called from a state callback, `close()` does
  not wait for the state callbacks.
- A live option chain's `close()` gives its running `onUpdate` callbacks and stages 2 seconds
  on `AsyncTradeSmartStream` (never cancelling them); called inside `onUpdate` it does not wait
  for that call. Closing the stream stops reading the socket, then closes its chains (without `u`)
  ([Deviations](deviations.md#live-option-chains)).
- A callback that throws an `Error` (not an `Exception`) stops the stream.

## The SDK's threads

Every thread the SDK creates is a **daemon** thread with a fixed name, so it never keeps your JVM
alive, and each ends on `close()`:

| Thread | Created by | Runs |
| --- | --- | --- |
| `tradesmart-http-N` | each client (its own `HttpClient`) | the JDK HTTP client's work |
| `tradesmart-async-N` | `AsyncTradeSmart` | completing the futures, the calls' steps, sliced orders |
| `tradesmart-timer-N` | `AsyncTradeSmart`, at its first wait (it also ends after 60 s with no wait pending, and comes back at the next) | ending rate-limit waits and retry back-offs (no thread waits) |
| `tradesmart-stream` | each stream | reading the WebSocket |
| `tradesmart-scheduler` | each stream | heartbeats, timeouts, reconnect delays |
| `tradesmart-callbacks` | each stream | your callbacks |
| `tradesmart-async` | `AsyncTradeSmartStream` | completing its futures, the `messages()` signals |
| `tradesmart-chains` | each stream, at its first automatic window change | the chains' automatic recentres |
| `tradesmart-chain-callbacks` | `AsyncTradeSmartStream`, at its chains' first update (its first task) | the chains' `onUpdate` callbacks |

On **JDK 21 and later** `close()` closes the JDK `HttpClient` and its threads end. On **JDK 17** the
JDK client has no `close()`: the SDK rejects new calls, lets in-flight calls finish within their own
timeouts, shuts its executor down and drops the client; the JDK's internal selector thread ends when
the client is garbage-collected. It is a daemon thread either way.
