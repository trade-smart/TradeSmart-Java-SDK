# Configuration

Every setting of the SDK lives in one immutable object, `ClientConfig`, shared by the clients and the
streams. The defaults suit most users; this page explains each setting, the environment variables,
the saved login, rate limits and retries, and the JVM settings that matter for connections. The
snippets use the imports of the [guide's introduction](README.md#about-the-code-on-these-pages).

```java
ClientConfig config = ClientConfig.builder().readTimeout(20).rateLimitMode("raise").build();
try (TradeSmart configured = TradeSmart.fromEnv(config)) {
  System.out.println(configured.config().readTimeout()); // 20.0
}
```

`build()` validates: an invalid value throws `ConfigurationException`, whose message names the
setting and never repeats the value. To change one value of an existing configuration use
`config.toBuilder()`. **All durations are in seconds**, as `double`.

`ClientConfig.fromMap(Map<String, ?>)` takes the contract's snake_case setting names with untyped
values, validated exactly as the Python SDK validates them (for configuration read from a file):

```java
ClientConfig fromFile =
    ClientConfig.fromMap(Map.of("read_timeout", 20, "rate_limit_mode", "raise", "max_retries", 3));
```

An unknown name is a `ConfigurationException`, and so is a value of the wrong kind (`2.0` or `true`
for an integer setting).

## All settings

| Builder setter | Default | Meaning |
| --- | --- | --- |
| `baseUrl` | `https://v2api.tradesmartonline.in/NorenWClientAPIv2` | REST base URL (a trailing `/` is removed). For the sandbox use `apiEnvironment`, never hand-set addresses ([Environments](#environments-production-and-sandbox)) |
| `wsUrl` | `wss://v2api.tradesmartonline.in/NorenWSAPI/` | WebSocket URL (sandbox: use `apiEnvironment`) |
| `authorizeUrl` | `https://v2api.tradesmartonline.in/OAuthlogin/authorize/oauth` | Login page for `loginUrl()` (sandbox: use `apiEnvironment`) |
| `scriptMasterBaseUrl` | `https://v2api.tradesmartonline.in` | Where the script master files are downloaded from (sandbox: use `apiEnvironment`) |
| `connectTimeout` | `5` | Seconds to open a connection |
| `readTimeout` | `10` | Seconds to wait for a response |
| `maxRetries` | `2` | Retries of a read after a network failure, 429 or server error (never a write) |
| `backoffBase`, `backoffCap` | `0.5`, `8` | Retry delay: grows from the base to the cap, randomised |
| `rateLimitMode` | `"wait"` | `"wait"` or `"raise"` ([Rate limits](#rate-limits-and-retries)) |
| `orderRateLimitMaxWait` | `1` | Seconds an order call (place, modify, cancel, exit) waits for a free slot before `RateLimitException` |
| `orderRateLimitPerSecond` | `10` | Order calls (place, modify, cancel, exit) per second, 1 to 30; above 10 only with `algoId` |
| `orderRateLimitPerMinute` | `600` | Order calls (place, modify, cancel, exit) per rolling 60 s, 1 to 600, at least the per-second rate. TradeSmart allows 600 per user per minute, modifications and cancellations included; lower it if your account is still on a lower limit |
| `algoId` | `null` | Exchange-approved algo ID sent on every `PlaceOrder` and `ModifyOrder` |
| `userAgent` | `tradesmart-java/2.3.0` | `User-Agent`; the SDK token is appended when your text lacks it |
| `logPayloads` | `false` | Log request payloads at DEBUG (redacted) |
| `checkTokenExpiry` | `true` | Refuse an `AccessToken` that passed 06:00 IST before sending |
| `heartbeatInterval` | `30` | Stream heartbeat every N seconds |
| `wsAuthTimeout` | `10` | Seconds to wait for the stream's login reply |
| `reconnectMaxAttempts` | `20` | Stream reconnect attempts; `null` is unlimited |
| `reconnectBackoffBase`, `reconnectBackoffCap` | `1`, `60` | Stream reconnect delay |
| `keepaliveExpiry` | `50` | Validated and kept; the JVM setting applies ([below](#connections-and-the-jvm)) |
| `maxConnections` | `10` | Concurrent REST requests per client |
| `maxKeepaliveConnections` | `5` | Validated (at most `maxConnections`) and kept; the JVM setting applies |
| `streamBacklogLimit` | `1000` | Messages waiting for your code before price updates are merged |
| `scriptMasterRefreshTime` | `"07:00"` | `HH:MM` IST after which a cached script master counts as stale |
| `scriptMasterRecheckMinutes` | `15` | Minimum minutes between checks for a newer script master |
| `instrumentsDir` | `null` | Folder for script master files; `null` is the per-user cache folder |
| `apiEnvironment` | `null` | `ApiEnvironment.PRODUCTION`, `ApiEnvironment.SANDBOX` or `null` (not set: `fromEnv()` takes `TRADESMART_ENVIRONMENT`, else production). Use this setting for the sandbox, never its addresses set by hand. |
| `maxStreamMessageBytes` | `1048576` (1 MiB) | Largest stream message, in UTF-8 bytes; a larger one closes that connection, which reconnects ([Security](security.md#input-limits)). Java only: `fromMap` name `max_stream_message_bytes` |
| `maxResponseBytes` | `67108864` (64 MiB) | Longest response body read (REST calls and script-master downloads); a longer one is abandoned: an order call's outcome is then unknown (`OrderStatusUnknownException`, never resent), a read throws `NetworkException` at once, never retried; the message names the setting, never the body. Java only: `fromMap` name `max_response_bytes` ([Deviations](deviations.md#size-limits)) |
| `environment` | `System::getenv` | Where `fromEnv` reads the `TRADESMART_*` variables (for tests and embedding; not a contract setting) |

Logging is not a setting: the SDK logs through SLF4J ([Logging](logging.md)).

## Connections and the JVM

The SDK uses the JDK's own `java.net.http.HttpClient`: one per client, HTTP/1.1, never following
redirects. Some of its behaviour is set for the whole JVM, not per client:

- **Idle connections.** The JDK keeps an idle connection for **1,200 seconds** by default, longer than
  TradeSmart's server (about a minute). The other TradeSmart SDKs close idle connections after
  `keepaliveExpiry` (50 s); a library must not change a JVM-wide setting, so in Java start your JVM
  with:

  ```text
  java -Djdk.httpclient.keepalive.timeout=50 ...
  ```

  The JDK notices a connection the server has closed and does not reuse it, so this is not needed
  for correct behaviour; it matches the other SDKs and avoids the rare race where the server closes a
  connection just as a request is sent on it (a read is then retried, a write reports an unknown
  outcome).
- **`maxConnections`** is enforced by the SDK: at most that many requests of one client are in flight;
  further ones wait for a free slot (an order at most `connectTimeout`, a read at most `readTimeout`,
  then `RequestTimeoutException` with nothing sent). `maxKeepaliveConnections` is checked against
  `maxConnections` but does not change the JDK's pool (its size is the JVM-wide
  `jdk.httpclient.connectionPoolSize`).
- **Proxies.** The SDK uses the JVM's proxy settings (`ProxySelector.getDefault()`:
  `-Dhttps.proxyHost`, `-Dhttps.proxyPort`, or `-Djava.net.useSystemProxies=true`), not the
  `HTTPS_PROXY` environment variable.
- **`jdk.httpclient.enableAllMethodRetry`.** This JVM property lets the JDK resend any request after
  a connection failure, a `POST` too. While it is set, the SDK refuses every state-changing call with
  `ConfigurationException` before anything is sent; reads still work.
- **`jdk.httpclient.HttpClient.log` and `javax.net.debug`.** These JDK debugging properties can print
  your access token; the SDK logs one WARN per JVM while either is set
  ([Security](security.md#jvm-flags-that-print-secrets)). A plain `http://` or `ws://` URL to a host
  that is not loopback also gets a WARN ([Security](security.md#plain-http-and-ws-urls)).

### Your own `HttpClient`

For custom TLS, an authenticating proxy or other needs, pass a client you built:

```java
java.net.http.HttpClient http =
    java.net.http.HttpClient.newBuilder()
        .followRedirects(java.net.http.HttpClient.Redirect.NEVER) // required
        .build();
TradeSmart.Options options =
    TradeSmart.Options.builder().accessToken(System.getenv("TRADESMART_ACCESS_TOKEN")).httpClient(http).build();
try (TradeSmart custom = new TradeSmart("YOUR_CLIENT_ID", options)) {
  System.out.println(custom);
}
```

It is used as it is (every request still asks for HTTP/1.1) and never closed by the SDK. A client
that follows redirects is refused with `ConfigurationException`, because the JDK cannot turn
redirects off per request. If its `Authenticator` answers a `401`, or a proxy answers `407`, the JDK
would send the request again: for a state-changing call the SDK lets that resend fail instead, so the
call reports an unknown outcome and the order is never sent twice. With your own client the
script-master downloads use it too, so a stale pooled connection can make the JDK send a download's
`GET` twice ([Deviations](deviations.md#script-master-downloads)).

## Environment variables and the saved login

`TradeSmart.fromEnv()`, `AsyncTradeSmart.fromEnv()` and the streams' `fromEnv` look credentials up in
this order:

| Value | Source |
| --- | --- |
| Client ID | `TRADESMART_CLIENT_ID`, else the saved login's |
| Access token | `TRADESMART_ACCESS_TOKEN` (only together with `TRADESMART_CLIENT_ID`), else the saved login's token when it was issued for the same Client ID. An expired saved login is not used |
| App Key, Secret Key | `TRADESMART_APP_KEY`, `TRADESMART_SECRET_KEY` (a client only): allow `generateSession()` when there is no token |
| Token file | `TRADESMART_TOKEN_FILE`, else `%APPDATA%\tradesmart\token.json` on Windows, else `$XDG_CONFIG_HOME/tradesmart/token.json` (fallback `~/.config/tradesmart/token.json`) |

The rows above are production's. In the sandbox the same values come from `TRADESMART_SANDBOX_CLIENT_ID`, `TRADESMART_SANDBOX_ACCESS_TOKEN`, `TRADESMART_SANDBOX_APP_KEY`, `TRADESMART_SANDBOX_SECRET_KEY` and `TRADESMART_SANDBOX_TOKEN_FILE` (default file `sandbox-token.json` in the same folder as `token.json`), and `TRADESMART_ENVIRONMENT` selects the environment ([Environments](#environments-production-and-sandbox)).

Every value is stripped of surrounding whitespace; a blank one counts as unset. A token set without a
Client ID is a `ConfigurationException`: a token from the environment is never paired with the saved
login's Client ID. The home folder comes from `HOME` (`USERPROFILE` on Windows), not from the JVM's
`user.home`, and a leading `~` in `TRADESMART_TOKEN_FILE` is that folder (`~otheruser` is not
expanded). A relative path is taken from the current directory.

**The saved login is shared with every TradeSmart SDK** (Python, JavaScript, Java, .NET, Go and
Rust). The login commands of all six (`java -jar tradesmart-2.3.0.jar login`, `python -m tradesmart
login`, `npx tradesmart login`, `dnx TradeSmart.Tool login`, `tradesmart login` for Go and Rust) write
the file (created readable only by you, replaced atomically), and the App Key and Secret Key they
save go to `credentials.json` in the same folder; on Linux and macOS the Java SDK refuses either file
when it is owned by another user or open to group or others
([Getting started](getting-started.md#3-log-in-once-a-day)).

## Environments: production and sandbox

The four addresses in the table above (`baseUrl`, `wsUrl`, `authorizeUrl`, `scriptMasterBaseUrl`) are
production's. To reach TradeSmart's sandbox, use the `apiEnvironment` setting (or
`TRADESMART_ENVIRONMENT`), **never** the sandbox addresses set by hand: the switch also separates the
login, the saved files and the variables, and refuses the production host in a sandbox client. Guide:
[The sandbox](sandbox.md).

- **Where it is decided.** `ClientConfig.apiEnvironment()` is `null` (not set) by default. Only
  `fromEnv()` (clients and streams) reads `TRADESMART_ENVIRONMENT`, which takes `production` or
  `sandbox` (spaces and case ignored; anything else throws `ConfigurationException`). A config that
  sets `apiEnvironment` decides; a variable that names the other environment is a
  `ConfigurationException`. The constructors `new TradeSmart(...)` never read the variable. The
  setting is not called `environment` because `ClientConfig.environment()` is the process-environment
  seam ([Deviations](deviations.md)); the key of `ClientConfig.fromMap` is `environment`.
- **Sandbox addresses.** In the sandbox every address left at its default is replaced by the
  constants `ClientConfig.SANDBOX_BASE_URL` (`https://kambala-uat.tradesmartonline.in/NorenWClientAPIV2`),
  `SANDBOX_WS_URL` (`wss://kambala-uat.tradesmartonline.in/NorenWSAPIExtra/`),
  `SANDBOX_AUTHORIZE_URL` (`https://kambala-uat.tradesmartonline.in/OAuthlogin/authorize/oauth`)
  and `SANDBOX_SCRIPT_MASTER_BASE_URL` (production's `https://v2api.tradesmartonline.in`).
  A sandbox client refuses the production host in `baseUrl`, `wsUrl` or `authorizeUrl`. A sandbox
  client's `config()` holds these addresses, and reusing it (`client.config().toBuilder()`) keeps them
  even if you change its `apiEnvironment` to `PRODUCTION` or clear it, so build a production client from
  a default `ClientConfig.builder()`, never from a sandbox client's config. A production client or
  stream with an address on the sandbox host logs one WARN line per address on the `tradesmart` logger:
  `environment 'production' uses the sandbox host in base_url; for the sandbox set environment
  sandbox; for production build the client from a default config, not from a sandbox client's
  config` (or `ws_url`, `authorize_url`).
- **Variables.** Production reads `TRADESMART_CLIENT_ID`, `TRADESMART_ACCESS_TOKEN`,
  `TRADESMART_APP_KEY`, `TRADESMART_SECRET_KEY` and `TRADESMART_TOKEN_FILE`; the sandbox reads
  only `TRADESMART_SANDBOX_CLIENT_ID`, `TRADESMART_SANDBOX_ACCESS_TOKEN`,
  `TRADESMART_SANDBOX_APP_KEY`, `TRADESMART_SANDBOX_SECRET_KEY` and
  `TRADESMART_SANDBOX_TOKEN_FILE`. Neither reads the other's.
- **Reading it back.** `apiEnvironment()` on a client or stream is `PRODUCTION` or `SANDBOX`;
  `toString()` shows it, and a sandbox client logs one INFO line (`sandbox environment: REST host
  <host>`).

## Rate limits and retries

The SDK enforces these limits per client instance (shared by every thread using that client):

| Calls | Per second | Per minute |
| --- | --- | --- |
| `placeOrder`, `modifyOrder`, `cancelOrder`, `exitOrder` (and `PlaceMultiOrder` via `request()`), one shared count | `orderRateLimitPerSecond` (10; up to 30 with `algoId`) | `orderRateLimitPerMinute` (600) |
| `quote` (and `GetQuotesMultiple` via `request()`) | 100 | 1,000 |
| `historicalData` | 100 | 500 |
| `optionChain`, the chain lookup of `optionChainSnapshot` (and `GetOptionChain` via `request()`) | 5 | 60 |
| everything else (GTT, OCO and iceberg calls included) | no limit | no limit |

The `optionChain` limit (group `option_chain`) is fixed, not a `ClientConfig` setting: the SDK
limits `GetOptionChain` to 5 calls a second and 60 a minute to protect the service (set by
TradeSmart). It follows `rateLimitMode` like the others (`RateLimitException` with the message
`client-side rate limit for option_chain (5 per second)` or `(60 per minute)` in `"raise"` mode).
A [live option chain](streaming.md#live-option-chains) on the stream sends no REST request at all.

- `"wait"` mode (default): a call waits for a free slot. An order call (a cancel too) waits at most
  `orderRateLimitMaxWait` (1 s); if it would need longer it throws `RateLimitException` (with
  `retryAfter()`) and is not sent. Reads keep waiting (on the async client, on a timer that holds
  no thread).
- `"raise"` mode: the call throws `RateLimitException` at once (`httpStatus()` `null`).
- Two clients do not share a limiter: use one client per account and process.

**Retries.** Only read calls are retried, only after `NetworkException`, `RequestTimeoutException`,
HTTP 429 and server errors, up to `maxRetries` times with a growing, randomised delay, or the
server's `Retry-After` when it is a plain number of seconds (an HTTP date is ignored). Order calls,
the login token exchange and the GTT and iceberg writes are **never** retried, and a script-master
download is a single attempt. How long a call can take in all, retries included (about 65 s for a read
with the defaults), and how to bound it: [Timeouts](timeouts.md).

## Low-latency setup

The network dominates the SDK's own cost, so most latency you can save is in where and how you run:

1. **Host close to TradeSmart.** Run on a server with a short, stable path to
   `v2api.tradesmartonline.in`, typically in India, with a fixed public IP that is your registered
   static IP.
2. **Warm start.** Create one client per process and keep it all day. Make a cheap read
   (`client.profile()`) shortly before you expect to trade, so a connection is open.
3. **Connections.** More than `maxConnections` concurrent requests from one client queue for a free
   slot.
4. **Fast stream callbacks.** Do the minimum in a callback (update state, put work on a queue). A
   slow callback delays every later message of that stream.
5. **Backlog merging.** If your code falls `streamBacklogLimit` messages behind, price and depth
   updates for the same instrument are merged so you always see the latest values; order and position
   updates are never merged or dropped. `stream.snapshot(key)` always holds the latest values.
