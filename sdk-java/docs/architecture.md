# Architecture

How the TradeSmart SDK for Java is built, for contributors and for anyone who wants to know what
happens under a call. You do not need this page to use the SDK.

## One contract, several SDKs

TradeSmart's SDKs (Python, JavaScript and TypeScript, Java, .NET, Go and Rust) follow one language-neutral behaviour
contract, kept in the repository's `specifications/` folder: the methods, models, validation rules,
order-safety rules, stream protocol and logging. The Python SDK is the reference implementation.
Shared **conformance vectors** (JSON files of inputs and expected results) and **test fixtures**
(recorded API responses with synthetic values) are run by every SDK's tests, so the SDKs behave the
same. Where Java has to differ, the difference is listed in [Deviations](deviations.md).

## Dependencies

The SDK is built on the JDK alone, plus two small libraries with no dependencies of their own:

| Need | Used |
| --- | --- |
| HTTP | `java.net.http.HttpClient` (HTTP/1.1, redirects never followed) |
| WebSocket | `java.net.http.WebSocket` |
| JSON | the SDK's own reader and writer: numbers keep their exact text until a field converts them, so no price or id passes through a `double` |
| Script-master zip | `java.util.zip` |
| Logging | `org.slf4j:slf4j-api` 2 (optional at run time on the class path; required on the module path) |
| Nullness | `org.jspecify:jspecify` (annotations; compile time only) |

No Jackson, OkHttp, Netty, Guava or Kotlin standard library, so nothing clashes with the versions in
your application and nothing is shaded. The build fails if any other runtime dependency appears.

## Layers

```text
TradeSmart / AsyncTradeSmart           public methods, parameters objects, futures
        │
   endpoints (impl)                    validation, request building, response models   (no I/O)
        │
   call engine (impl)                  rate limits, retries of reads, classification,
        │                              the order outcome log, interruption rules
   transport (impl)                    one JDK HttpClient per client, the connection limit,
        │                              timeouts, the failure-kind mapping
   java.net.http
```

- **Sans-I/O core.** Building a request (`jData` encoding, validation), classifying a response
  (success word, `Not_Ok`, HTTP status), the retry decision and the outcome log are plain functions
  shared by both clients. The blocking and async clients differ only in how they wait.
- **Order safety.** A state-changing request is handed to the HTTP client at most once and never
  retried. Every failure is mapped to a kind with a "sent or not" answer; a kind that cannot be told
  apart maps to the safer one (`OrderStatusUnknownException` for a write).
- **Models are generated** from the shared model definitions (`specifications/models.json`) into
  records and open enums; a test fails when the generated sources are stale.
- **Streams** run a reader that only parses and queues, a scheduler for heartbeats and reconnects,
  and a dispatcher thread for your callbacks, so a slow callback never delays the connection.
- **Instruments** are downloaded once per daily refresh into a cache folder shared with the
  JavaScript SDK, and parsed on each call.

## Packaging

One Maven module, `in.tradesmartonline:tradesmart`, built with the Maven Wrapper in Docker. The jar
is a JPMS module, `in.tradesmartonline.sdk`, exporting the public packages only (the root package,
`errors`, `models`, `enums`, `stream`, `params`, `greeks`, `analytics` and `testing`; never `impl`
or the login command's `cli`), and also works on the class path; its `Main-Class` is the login
command. Sources and Javadoc jars are built with it. Java 17 is the floor
(`--release 17`); the tests run on JDK 17, 21, 25 and the current release.

## Testing

See [Testing your code](testing.md#the-sdks-own-tests) and
[CONTRIBUTING.md](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/CONTRIBUTING.md).
Static analysis: Error Prone with NullAway (JSpecify mode) as the strict check, `-Xlint:all -Werror`,
Javadoc doclint, and google-java-format.
