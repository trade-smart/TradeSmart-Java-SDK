# Logging

The SDK logs through **SLF4J 2** (`org.slf4j:slf4j-api`, one of its two runtime dependencies). It
never writes to `System.out` or `System.err` and never configures logging: your application's
logging library decides what is shown and where.

## Plugging in your logging library

Put one SLF4J provider on the class path, as for any SLF4J library:

| Your logging | Add (Maven `artifactId`) |
| --- | --- |
| Logback | `ch.qos.logback:logback-classic` |
| Log4j 2 | `org.apache.logging.log4j:log4j-slf4j2-impl` |
| `java.util.logging` | `org.slf4j:slf4j-jdk14` |
| A simple console logger (scripts) | `org.slf4j:slf4j-simple` |

Spring Boot applications already have Logback. Without any provider, SLF4J prints one line saying it
fell back to a no-operation logger (that line is SLF4J's own, not the SDK's) and the SDK's messages
are dropped. On the class path the SDK also runs without the `slf4j-api` jar at all: it then logs nothing. A
modular application (on the module path) needs the jar, because the module `requires org.slf4j`.

Then set levels by logger name. For Logback (`logback.xml`):

```xml
<configuration>
  <appender name="OUT" class="ch.qos.logback.core.ConsoleAppender">
    <encoder><pattern>%d %-5level %logger - %msg%n</pattern></encoder>
  </appender>
  <logger name="tradesmart.orders" level="INFO"/>
  <logger name="tradesmart.transport" level="WARN"/>
  <root level="INFO"><appender-ref ref="OUT"/></root>
</configuration>
```

## Logger names

`tradesmart` (the root), `tradesmart.transport`, `tradesmart.orders`, `tradesmart.stream` and
`tradesmart.instruments`: the same names as the Python and JavaScript SDKs, so one logging setup can
cover them all.

## What is logged

| Level | Logger | What |
| --- | --- | --- |
| DEBUG | `tradesmart.transport` | One line per REST call (endpoint, HTTP status, time); request payloads only with `logPayloads(true)`, redacted |
| DEBUG | `tradesmart` | The acknowledged GTT or OCO alert id differs from the one sent |
| INFO | `tradesmart` | One line when a sandbox client or stream is built: `sandbox environment: REST host <host>`. Nothing in production |
| WARN | `tradesmart` | A production client or stream with an address on the sandbox host: `environment 'production' uses the sandbox host in <field>; …` (one line per field; see [The sandbox](sandbox.md#go-live)) |
| INFO | `tradesmart.orders` | One line per order call: `PlaceOrder accepted order_id=26110700000001 in 42 ms` (`accepted`, `rejected`, `unknown`, `not_sent`; see [Orders](orders.md#order-logging)). Invalid parameters log no line |
| WARN | `tradesmart.orders` | Every unknown outcome (`<Endpoint>: order status unknown; check orders() before acting`; a GTT or OCO write names `pending_gtts()`); an interrupt or cancelled future after the request was handed over (`<Endpoint>: outcome unknown - check orders()`; a GTT or OCO write: `check pending_gtts()`) |
| INFO | `tradesmart` | A save restricted the SDK's own existing token folder to its owner: group and others could access it ([Security](security.md#token-and-keys-files)) |
| WARN | `tradesmart.transport` | Once per JVM and property: a JVM flag that can print the access token is set (`jdk.httpclient.HttpClient.log` with headers, `javax.net.debug`, `jdk.internal.httpclient.debug`, `jdk.internal.httpclient.websocket.debug`); once per setting and URL (up to 64 distinct ones, then every time): a plain `http://` or `ws://` URL to a host that is not loopback ([Security](security.md)) |
| WARN | `tradesmart` | A save: a token or keys folder open to group or others that the SDK leaves unchanged (once per folder per run, up to 64 distinct folders, then every time); a folder mode or a file ACL that could not be read or set; a drive with neither POSIX permissions nor ACLs ([Security](security.md#token-and-keys-files)) |
| WARN | `tradesmart.stream` | A message over `max_stream_message_bytes` (the connection is closed); oversized drops in a row ending the stream ([Security](security.md#input-limits)); the first `Error` in a heartbeat tick (the ticks go on; later ones at DEBUG) |
| WARN | `tradesmart.stream`, others | Connection lost and reconnect attempts; a slow consumer (merging started and ended); a cached script master used after a failed re-check |
| ERROR | `tradesmart.stream` | An exception thrown by your callback; a terminal error nobody receives; a `VirtualMachineError` (other than `StackOverflowError`) in a heartbeat tick, which ends the ticks until the next connect |

## Secrets are masked

Tokens, the secret key, the app key, checksums and login codes are replaced by `***` in every message
the SDK passes to SLF4J, in exception messages and in the bodies stored on exceptions. Prices, symbols
and payloads are never logged by default. Masking is by key name and pattern: values you log
yourself under other names are not masked. Key names are matched in any letter case with `_` and
`-` ignored (`secretKey`, `app-key`, `refresh_token`). Control and bidi characters in server text
become spaces in log lines and messages.

A logging library that throws never breaks the call that logged: the SDK drops the failed line.

## JVM flags that print secrets

The JDK's own diagnostics are not masked: `-Djdk.httpclient.HttpClient.log=headers` (or `all`) prints
the `Authorization` header with your token, and `-Djavax.net.debug` can dump the decrypted TLS
traffic; so can `jdk.internal.httpclient.debug` and `jdk.internal.httpclient.websocket.debug` set to
`true`. The SDK warns once per JVM for each one that is set; see
[Security](security.md#jvm-flags-that-print-secrets).
