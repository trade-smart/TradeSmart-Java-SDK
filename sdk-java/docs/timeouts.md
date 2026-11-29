# Timeouts: how long a call can take

Every REST call has its own limits, set in [`ClientConfig`](configuration.md#all-settings). There is
no single deadline for a whole call: a read that is retried can take several times the read timeout.
This page adds the limits up so you can choose your own bound.

## One attempt

| Step | Limit with the defaults | Setting |
| --- | --- | --- |
| Client-side rate limit (`"wait"` mode) | an order at most 1 s, then `RateLimitException`; a read waits as long as its window needs (up to 60 s for the per-minute windows; longer when many calls are queued; bound it with `orTimeout`) | `orderRateLimitMaxWait`, `rateLimitMode` |
| Waiting for a free connection (more than `maxConnections` requests in flight) | an order 5 s, a read 10 s, then `RequestTimeoutException` with nothing sent | `connectTimeout`, `readTimeout` |
| The request: sending it and receiving the response | 10 s | `readTimeout` |
| Grace for the JDK to report a header timeout | 1 s | fixed |

An order is never retried, so its worst case is one attempt: about **17 seconds** with the defaults
(1 s rate-limit wait, 5 s connection wait, 10 s request, 1 s grace).

## A read, across its retries

A read is retried up to `maxRetries` times (2) after a network failure, a timeout, HTTP 429 or a
server error, with a back-off below `backoffBase × 2^n` (0.5 s, then 1 s), never above `backoffCap`
(8 s). With the defaults the worst case is three attempts that each time out:

3 × (10 s connection wait + 10 s request + 1 s grace) + 0.5 s + 1 s ≈ **65 seconds**,

plus any client-side rate-limit wait before each attempt. A server that answers a failed attempt with
`Retry-After` replaces that back-off with its value, capped at `backoffCap` (8 s), so a slow server
that also sends `Retry-After` can stretch the worst case to about 79 seconds.

To shorten it, lower `readTimeout` or `maxRetries` (`maxRetries(0)` makes every read one attempt).

## Bounding a whole call yourself

On `AsyncTradeSmart`, `orTimeout` bounds the whole call, retries and waits included. Completing the
future counts as a cancellation ([Threads and cancellation](threads-and-cancellation.md)): a read
stops, an order that was not handed over yet is not sent.

```java
CompletableFuture<List<Position>> positions =
    asyncClient.positions().orTimeout(15, TimeUnit.SECONDS);
```

On `TradeSmart`, run the call on a thread of your own and interrupt it when your deadline passes;
an interrupted read stops and is not retried.

```java
ExecutorService pool = Executors.newSingleThreadExecutor();
Future<List<Position>> task = pool.submit(() -> client.positions());
try {
  System.out.println(task.get(15, TimeUnit.SECONDS).size());
} catch (TimeoutException e) {
  task.cancel(true); // interrupts the read: nothing is at risk
} finally {
  pool.shutdown();
}
```

Interrupting or cancelling an **order** after it was handed over does not unsend it: its outcome is
unknown, and you check `orders()` before sending anything again
([Orders: recovery](orders.md#recovery-tag-every-order-never-resend-blindly)).

## Waiting costs no thread on the async client

On `AsyncTradeSmart` a call that waits for the rate limiter or for its retry back-off holds no
thread while it waits: the wait is a timer on the client's `tradesmart-timer-N` thread. A burst of
2,000 `quote` calls over the 100-per-second limit therefore waits on timers, not on 1,900 threads.
