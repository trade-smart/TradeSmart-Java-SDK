# TradeSmart SDK for Java: user guide

`in.tradesmartonline:tradesmart` is TradeSmart's official SDK for the
[TradeSmart API V2](https://apidocs.tradesmartonline.in/v2/): log in, read your account, find
instruments, place and manage orders, and stream live prices and order updates from Java 17 or newer
(Kotlin and Scala too).

This guide is for traders and developers who want to automate trading on a TradeSmart account. You do
not need to read the SDK's source code: everything you need is here and in the
[reference](reference.md). **TradeSmart SDK behaviour 2.0 — full**: every item the shared behaviour
contract requires or recommends is implemented: OCO orders, option Greeks and analytics, the login
command with saved keys, and an offline broker for tests.

## The 10-minute path

1. **Get API access** on the TradeSmart web platform (<https://web.tradesmartonline.in/api>): generate
   an API key with your static IP and the Redirect URL `http://127.0.0.1:8080/callback`. The dashboard
   shows an **App ID**; that is the **App Key** of this SDK.
2. **Add the dependency** `in.tradesmartonline:tradesmart:2.3.0` (Java 17 or newer).
3. **Log in** once a day (the token is valid until 06:00 IST) with `java -jar tradesmart-2.3.0.jar login`
   (or any TradeSmart SDK's login command: all six save the same login).
4. **Call the API** with `TradeSmart.fromEnv()`: no keys in your code.
5. **Place, check, modify and cancel** your first order.

Step by step, with copy-paste code: **[Your first order in 10 minutes](getting-started.md)**.

## Pages

| Page | What is in it |
| --- | --- |
| [Getting started](getting-started.md) | API access, install, login, first call, first order (place, status, modify, cancel), live updates, common errors |
| [Orders](orders.md) | Every order call and parameter, prices, validation, the status lifecycle, recovery by tag, rate limits, sliced orders, GTT and OCO orders, logging |
| [Streaming](streaming.md) | `TradeSmartStream` and `AsyncTradeSmartStream`: listeners, callbacks, `messages()`, live option chains, reconnects, message types, snapshots |
| [Instruments and market data](instruments.md) | Search, the script master and when it is refreshed, quotes, candles, option chains |
| [Option Greeks](greeks.md) | `optionGreeks`: models, underlying selection, rates, units, `status`; the pure functions of `OptionPricing` |
| [Option analytics](analytics.md) | The live option chain, `optionChainSnapshot` with PCR and max pain, `buildup`, the functions of `Analytics` |
| [The login command](login.md) | `java -jar` `login`, `token-path`, `logout`; options, saved keys, Docker, the module path |
| [The sandbox](sandbox.md) | TradeSmart's test environment: get access, log in with `--sandbox`, switch your code, go live, how it differs |
| [Errors](errors.md) | The exception tree, what each exception carries, what "unknown" means, troubleshooting |
| [Configuration](configuration.md) | Every `ClientConfig` setting, environment variables, the saved login, rate limits and retries, the JVM's connection settings |
| [Threads and cancellation](threads-and-cancellation.md) | Interrupts, `future.cancel`, timeouts on futures, which thread runs your code, virtual threads |
| [Timeouts](timeouts.md) | How long a call can take with its retries (about 65 s for a read with the defaults), and how to bound it |
| [Logging](logging.md) | SLF4J and your logging library, what is logged, how secrets are masked |
| [Security](security.md) | JVM flags that print your token, plain `http://` and `ws://` URLs and the warnings the SDK logs for both, input limits, the token files' permissions |
| [Testing your code](testing.md) | The offline broker (REST, stream, failure drills, assumed shapes), other seams, the SDK's own tests |
| [Reference](reference.md) | Every method, helper, enum, model and exception in one page |
| [Deviations](deviations.md) | Where the Java SDK differs from the Python reference SDK, and why |
| [Architecture](architecture.md) | How the SDK is built |

## About the code on these pages

Every Java block in this guide is compiled by the SDK's test suite, so it matches the real API. A
block that is a whole class is complete: copy it into a `.java` file. Shorter blocks are statements,
in which `client` is a `TradeSmart` and `asyncClient` an `AsyncTradeSmart`, with these imports:

```text
import in.tradesmartonline.sdk.*;
import in.tradesmartonline.sdk.enums.*;
import in.tradesmartonline.sdk.errors.*;
import in.tradesmartonline.sdk.models.*;
import in.tradesmartonline.sdk.params.*;
import in.tradesmartonline.sdk.stream.*;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
```

A block that uses the `greeks`, `analytics` or `testing` package imports its classes itself.

## More

- [Examples](https://github.com/trade-smart/TradeSmart-Java-SDK/tree/main/sdk-java/examples):
  runnable programs (login, read your account, quotes and candles, place and cancel on a test
  account, a stream, a sliced order, GTT, OCO, Greeks, analytics, a live option chain, a sandbox check, and a JUnit
  test on the offline broker).
- [Changelog](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/CHANGELOG.md).

> Trading involves real money. The SDK never retries an order and tells you when an order's outcome is
> unknown; read [Orders](orders.md#recovery-tag-every-order-never-resend-blindly) before running a
> strategy.
