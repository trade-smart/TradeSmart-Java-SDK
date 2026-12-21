# TradeSmart SDK for Java

TradeSmart's official SDK for the [TradeSmart API V2](https://apidocs.tradesmartonline.in/v2/), for
the JVM (Java 17 or newer; Kotlin and Scala use it as it is). Log in once a day, read your account,
find instruments, place and manage orders, and stream live prices and order updates.

> **Version 2.3.0. TradeSmart SDK behaviour 2.0 — full.** Everything the
> behaviour contract requires or recommends is implemented and passes the shared conformance
> vectors: OCO orders, option Greeks and analytics, the login command with saved keys, and an
> offline broker for tests. Trading involves real money: read the
> [Orders guide](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/docs/orders.md)
> before sending anything that changes state, and try your program in the
> [sandbox](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/docs/sandbox.md) first.

## What you get

- **Two clients, two streams:** `TradeSmart` (blocking) and `AsyncTradeSmart` (every method returns a
  `CompletableFuture`); `TradeSmartStream` (a listener) and `AsyncTradeSmartStream` (callbacks or a
  `Flow.Publisher`). All are thread-safe; the two clients and `TradeSmartStream` are
  `AutoCloseable` (`AsyncTradeSmartStream.close()` returns a `CompletableFuture`).
- **Orders:** place, modify, cancel and exit; large orders sent in slices; GTT (good-till-triggered)
  orders. Orders are never retried automatically, and an unclear outcome is reported
  (`OrderStatusUnknownException`), not guessed. OCO orders: a target and a stop-loss held as one
  multi-day exit (`placeOco`, `modifyOco`, `cancelOco`).
- **Market data:** instrument search, the script master, quotes, candles and option chains.
- **Option Greeks and analytics:** implied volatility and Greeks of an option (`optionGreeks`,
  Black-76 or Black-Scholes-Merton, also as pure functions in `OptionPricing`), chain snapshots with
  the put-call ratio and max pain (`optionChainSnapshot`), and open-interest buildup (`buildup`,
  `Analytics`). Estimates and indicators, never orders.
- **Live streaming:** prices and order updates over a WebSocket that reconnects and resubscribes by
  itself, and live option chains (`stream.optionChain`): a chain's rows, PCR and max pain kept
  current by touchline ticks, with contracts from the script master and no REST requests.
- **A login command:** `java -jar tradesmart-2.3.0.jar login` logs in once a day in the browser and
  saves the token (and the keys you typed, unless `--no-save-keys`) for `fromEnv()`, shared with
  every TradeSmart SDK (Python, JavaScript, Java, .NET, Go and Rust).
- **The sandbox:** one switch (`apiEnvironment(ApiEnvironment.SANDBOX)` or
  `TRADESMART_ENVIRONMENT=sandbox`) runs the same program against TradeSmart's test environment,
  with its own login (`login --sandbox`), files and variables.
- **An offline broker for tests:** `OfflineBroker` runs a local TradeSmart inside your test, REST
  and stream, with failure drills; your code uses the real clients.
- **Exact numbers:** prices and money are `BigDecimal`, never `double`; no number in a response is
  read through a `double`. Models are records; absent values are `null` (JSpecify `@Nullable`).
- **Small:** two runtime dependencies, `slf4j-api` and `jspecify` (annotations only), and nothing
  that clashes with your application's own libraries. A JPMS module (`in.tradesmartonline.sdk`) that
  also works on the class path.

## Install

Maven:

```xml
<dependency>
  <groupId>in.tradesmartonline</groupId>
  <artifactId>tradesmart</artifactId>
  <version>2.3.0</version>
</dependency>
```

Gradle (Kotlin DSL):

```kotlin
implementation("in.tradesmartonline:tradesmart:2.3.0")
```

In a modular application add `requires in.tradesmartonline.sdk;` to your `module-info.java`.

**Kotlin:** `in` is a keyword in Kotlin, so write the package with backticks:

```kotlin
import `in`.tradesmartonline.sdk.TradeSmart
```

You also need a TradeSmart API app (free, self-service on the TradeSmart web platform's API
Dashboard): its **App Key** (shown as "App ID"), **Secret Key**, your **Client ID**, the Redirect URL
`http://127.0.0.1:8080/callback` and your static IP. Step by step:
[Get API access](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/docs/getting-started.md#1-get-api-access).

No TradeSmart account yet? [Open one online](https://signup.tradesmartonline.in/?utm_source=JavaSDK&utm_medium=Organic&utm_campaign=SDK_Open_Demat&utm_content=registry&channel=Organic&platform=web).

## Quick start

Log in once a day (the token is valid until 06:00 IST) with `java -jar tradesmart-2.3.0.jar login`.
Every TradeSmart SDK's login command (Python, JavaScript, Java, .NET, Go and Rust) saves the same
login file, so one login serves every SDK. Or set `TRADESMART_CLIENT_ID` and
`TRADESMART_ACCESS_TOKEN` in the environment. Then:

```java
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.models.Limits;

public class QuickStart {
  public static void main(String[] args) {
    try (TradeSmart client = TradeSmart.fromEnv()) { // the saved login or the TRADESMART_* variables
      System.out.println(client.profile().userId());
      Limits limits = client.margins();
      System.out.println(limits.cash()); // a BigDecimal, or null when TradeSmart sent none
    }
  }
}
```

The same with the async client:

```java
import in.tradesmartonline.sdk.AsyncTradeSmart;

public class QuickStartAsync {
  public static void main(String[] args) {
    try (AsyncTradeSmart client = AsyncTradeSmart.fromEnv()) {
      client
          .profile()
          .thenAccept(profile -> System.out.println(profile.userId()))
          .join();
    }
  }
}
```

**Long-running programs:** the JDK's HTTP client keeps idle connections for 20 minutes, longer than
TradeSmart's server does. Start your JVM with `-Djdk.httpclient.keepalive.timeout=50` to match the
50 seconds the other TradeSmart SDKs use
([Configuration](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/docs/configuration.md#connections-and-the-jvm)).

**New here?** Follow
[Your first order in 10 minutes](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/docs/getting-started.md):
API access, install, login, and a first order placed, checked, modified and cancelled.

## User guide

| Page | What is in it |
| --- | --- |
| [Getting started](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/docs/getting-started.md) | API access, install, login, first call, first order |
| [Orders](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/docs/orders.md) | Every order call, prices, validation, order status, recovery after an unclear outcome, sliced orders, GTT |
| [Streaming](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/docs/streaming.md) | Live prices and order updates, both stream classes, live option chains |
| [Instruments and market data](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/docs/instruments.md) | Search, script master, quotes, candles, option chains |
| [Option Greeks](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/docs/greeks.md) | `optionGreeks`, the models, the status rules, `OptionPricing` |
| [Option analytics](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/docs/analytics.md) | Live option chains, chain snapshots, PCR, max pain, buildup, `Analytics` |
| [The login command](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/docs/login.md) | `login`, `token-path`, `logout`, saved keys, Docker |
| [The sandbox](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/docs/sandbox.md) | TradeSmart's test environment: get access, log in with `--sandbox`, switch your code, go live |
| [Errors](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/docs/errors.md) | The exception tree and troubleshooting |
| [Configuration](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/docs/configuration.md) | Settings, environment variables, rate limits, retries, the JVM's connection settings |
| [Threads and cancellation](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/docs/threads-and-cancellation.md) | Interrupts, `future.cancel`, the SDK's threads, virtual threads |
| [Timeouts](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/docs/timeouts.md) | How long a call can take with its retries, and how to bound it |
| [Logging](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/docs/logging.md) | SLF4J, Logback, Log4j 2, `java.util.logging` |
| [Security](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/docs/security.md) | JVM flags that print your token, plain URLs, input limits, the token files' permissions |
| [Testing your code](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/docs/testing.md) | The offline broker and its drills, other seams, the SDK's own tests |
| [Reference](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/docs/reference.md) | Every method, model, enum and exception |
| [Deviations](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/docs/deviations.md) | Where the Java SDK differs from the Python reference, and why |
| [Architecture](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/docs/architecture.md) | How the SDK is built |

Runnable programs are in
[`examples/`](https://github.com/trade-smart/TradeSmart-Java-SDK/tree/main/sdk-java/examples). The
ones that place orders are marked for a test account and are a dry run unless you pass `--place`.

## Support

- Bugs and questions: [GitHub issues](https://github.com/trade-smart/TradeSmart-Java-SDK/issues).
- Security issues: the [security policy](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/SECURITY.md).
- Account and API access: `support@tradesmartonline.in`.
- Changes: [changelog](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/CHANGELOG.md).
- Contributing: [CONTRIBUTING.md](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/CONTRIBUTING.md).

## Licence

Apache License 2.0, see [LICENSE](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/LICENSE)
and [NOTICE](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/NOTICE).
Copyright (c) 2026 TradeSmart Fintech Securities Limited.
