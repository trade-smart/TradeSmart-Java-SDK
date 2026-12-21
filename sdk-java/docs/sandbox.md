# The TradeSmart sandbox

The sandbox is TradeSmart's UAT (test) server, offered to clients as a test
environment. It has its own login page, its own API addresses and its own user id, and it is not your
live account. The SDK reaches it with one switch: you do not set any address by hand. Code
blocks are _illustrative_.

Contents: [What the sandbox is for](#what-the-sandbox-is-for) · [Get sandbox access](#get-sandbox-access) ·
[Log in](#log-in) · [Switch your code](#switch-your-code) · [Go live](#go-live) · [Production and the sandbox together](#production-and-the-sandbox-together) ·
[How the sandbox differs](#how-the-sandbox-differs) · [Sandbox or offline broker](#sandbox-or-offline-broker) ·
[Versions](#versions)

## What the sandbox is for

Use it to check, end to end and against TradeSmart's own systems, that your program logs in, reads
data, places, modifies and cancels orders and receives updates, before it touches your live account. It
is not for predicting fills or judging a strategy's results: an order fills only against a matching
opposite order (see [How the sandbox differs](#how-the-sandbox-differs)).

## Get sandbox access

Sandbox access is enabled by TradeSmart for each client; the SDK cannot do it for you.

1. **Ask for access.** Email `support@tradesmartonline.in` or call `022 6120 8000`. TradeSmart enables
   sandbox access and sends you the details: your **sandbox user id** and a login for the sandbox web
   terminal. The sandbox user id is **different from your production Client ID**.
2. **Log in to the sandbox web terminal** at <https://webuat.tradesmartonline.in/> and create an
   **App Key** and **Secret Key** there. Production keys do not work in the sandbox, and sandbox keys do
   not work in production.
3. **Register the Redirect URL** `http://127.0.0.1:8080/callback` on that App Key.
4. **Register your static IP** on it, as for production.

TradeSmart sets the sandbox account's limits to ₹10 lakh when it enables access.

## Log in

```bash
java -jar tradesmart-2.3.0.jar login --sandbox
```

The command asks for your sandbox user id and the sandbox App Key and Secret Key (or reads
`TRADESMART_SANDBOX_CLIENT_ID`, `TRADESMART_SANDBOX_APP_KEY` and `TRADESMART_SANDBOX_SECRET_KEY`), opens
the sandbox login page, receives the code on `http://127.0.0.1:8080/callback` and saves the token. Its
first line is `SANDBOX: logging in to the TradeSmart sandbox (UAT), not your live account.` and it prints
`Logged in to the SANDBOX as <NAME> (<ID>).`, so you always see which account you logged in to. After the login it prints `Saved to <path>;
TradeSmart.fromEnv() uses it when the config sets environment sandbox or
TRADESMART_ENVIRONMENT=sandbox.` Its prompts start with `Sandbox` (`Sandbox client id:`), and a production variable it ignores is named right
before that value is asked for (`TRADESMART_CLIENT_ID is ignored in the sandbox; set
TRADESMART_SANDBOX_CLIENT_ID`). When `TRADESMART_ENVIRONMENT=sandbox` rather than `--sandbox` chose the
sandbox, the commands add the line `(selected by TRADESMART_ENVIRONMENT=sandbox; unset it, or set it to
production, for your live account)`.

The sandbox login is kept apart from your production login:

| Item | Production | Sandbox |
| --- | --- | --- |
| Token file | `token.json` | `sandbox-token.json` (in the same per-user folder as the default `token.json`, even when `TRADESMART_TOKEN_FILE` moves the production file; holds `"environment": "sandbox"`) |
| Saved keys | `credentials.json` | `sandbox-credentials.json` |
| Variables | `TRADESMART_CLIENT_ID`, `TRADESMART_ACCESS_TOKEN`, `TRADESMART_APP_KEY`, `TRADESMART_SECRET_KEY`, `TRADESMART_TOKEN_FILE` | `TRADESMART_SANDBOX_CLIENT_ID`, `TRADESMART_SANDBOX_ACCESS_TOKEN`, `TRADESMART_SANDBOX_APP_KEY`, `TRADESMART_SANDBOX_SECRET_KEY`, `TRADESMART_SANDBOX_TOKEN_FILE` |

When you choose the environment with the switch (below), neither environment reads the other's
variables or files, so a production token is never sent to the sandbox and a sandbox token never to production. `java -jar tradesmart-2.3.0.jar token-path --sandbox`
shows the sandbox file and `java -jar tradesmart-2.3.0.jar logout --sandbox` removes it. The login
command refuses to save over, or remove, a file that holds the other environment's login, so copying
`token.json` to `sandbox-token.json` does not work: a sandbox client refuses the copy with a message
naming `java -jar tradesmart-2.3.0.jar login --sandbox`; `login --sandbox` refuses to save over it
and `logout --sandbox` refuses to remove it, both naming the command that removes it. Remove
the copy with the production logout, `java -jar tradesmart-2.3.0.jar logout --token-file <path of the
copy>` (or delete the file), then run `java -jar tradesmart-2.3.0.jar login --sandbox`. (Run both with `TRADESMART_ENVIRONMENT` unset: while it says `sandbox`, the commands without
`--sandbox` act on the sandbox too.) Like production, the sandbox token is valid until 06:00 IST.

Every TradeSmart SDK's login command reads and writes the same `sandbox-token.json`, so one sandbox
login serves all six SDKs on the machine, as `token.json` does for production
(`python -m tradesmart login --sandbox`, `npx tradesmart login --sandbox`,
`java -jar tradesmart-<version>.jar login --sandbox`, `dnx TradeSmart.Tool login --sandbox`, and the
Go and Rust SDKs' `tradesmart login --sandbox`).

## Switch your code

Ask for the sandbox in the configuration, then build the client with `fromEnv(config)`
(_illustrative_):

```java
ClientConfig config = ClientConfig.builder().apiEnvironment(ApiEnvironment.SANDBOX).build();
try (TradeSmart client = TradeSmart.fromEnv(config)) {
  System.out.println(client.apiEnvironment()); // SANDBOX
  System.out.println(client.profile().uname());
}
```

Or leave the code unchanged and set the variable in the shell that runs it:

```bash
export TRADESMART_ENVIRONMENT=sandbox        # PowerShell: $env:TRADESMART_ENVIRONMENT = "sandbox"
java -jar my-app.jar                         # TradeSmart.fromEnv() is now a sandbox client
```

The variable takes `production` or `sandbox` (spaces and letter case are ignored); anything else, such
as `uat` or `prod`, throws `ConfigurationException`, never a silent fall-back to production. When the
config sets `apiEnvironment` and the variable names the other one, that is a `ConfigurationException`
too ("remove one"). Only `fromEnv()` reads `TRADESMART_ENVIRONMENT`: building a client with
`new TradeSmart(clientId, options)` and a config does not. The setting's name is `apiEnvironment` because
`ClientConfig.environment()` is already the seam for the process environment; its config key (for
`ClientConfig.fromMap`) is `environment`.

The variable applies only where it is set: a new terminal, an IDE run configuration, a scheduled job or
a CI job without it gives a production client, and a misspelled name (such as `TRADESMART_ENVIROMENT`)
is not noticed. So a program that places orders should name the environment in its config, and check
it once at start-up, before any order (_illustrative_):

```java
TradeSmart sandbox =
    TradeSmart.fromEnv(ClientConfig.builder().apiEnvironment(ApiEnvironment.SANDBOX).build());
if (sandbox.apiEnvironment() != ApiEnvironment.SANDBOX) {
  throw new IllegalStateException("not the sandbox: " + sandbox); // stop before anything is sent
}
```

Versions before 2.3.0 know neither the `apiEnvironment` setting nor `TRADESMART_ENVIRONMENT` and the
`TRADESMART_SANDBOX_*` variables: they ignore the variables and run in production. A start-up check of
`client.apiEnvironment()` stops such a program too (the method does not exist there, so it does not
compile), so keep it in every program that places orders.

**Streams.** A stream built with `TradeSmartStream.fromEnv(...)` takes its environment from its own
config or the variable, never from a client you built: a client made with
`apiEnvironment(ApiEnvironment.SANDBOX)` next to a bare `TradeSmartStream.fromEnv(listener)` (for example
in a second program) gives a production stream. Build the stream with
`TradeSmartStream.fromClient(client, listener)`, which uses the client's environment and login, or pass
it the same config, and print `stream.apiEnvironment()` before relying on its updates.

In the sandbox the SDK uses these addresses, which are also public constants of `ClientConfig`:

| Name | Value |
| --- | --- |
| `ClientConfig.SANDBOX_BASE_URL` | `https://kambala-uat.tradesmartonline.in/NorenWClientAPIV2` |
| `ClientConfig.SANDBOX_WS_URL` | `wss://kambala-uat.tradesmartonline.in/NorenWSAPIExtra/` |
| `ClientConfig.SANDBOX_AUTHORIZE_URL` | `https://kambala-uat.tradesmartonline.in/OAuthlogin/authorize/oauth` |
| `ClientConfig.SANDBOX_SCRIPT_MASTER_BASE_URL` | `https://v2api.tradesmartonline.in` (the sandbox uses production's script master) |

Use the switch; never type these addresses into `ClientConfig` yourself. If you do, without
`apiEnvironment(ApiEnvironment.SANDBOX)`, the client is a production client: it reads your production
login (`TRADESMART_*`, `token.json`), sends it to those addresses and reports `PRODUCTION`. A sandbox
client refuses the production host in `baseUrl`, `wsUrl` or `authorizeUrl` with a
`ConfigurationException`, and also a host there holding a non-ASCII character or a `%` or `\` (an
encoded host, which a browser could decode to the production host).

`toString()` (`TradeSmart(client_id=X, environment=sandbox)`), `client.apiEnvironment()` and
`stream.apiEnvironment()` always report the environment. A sandbox client or stream also logs one INFO
line, `sandbox environment: REST host <host>`, on the logger `tradesmart` when it is built; you see it
only with an SLF4J provider on the class path that shows `tradesmart` at INFO (for example
`org.slf4j:slf4j-simple`, whose default level is INFO); without a provider SLF4J drops every line (see
[Logging](logging.md)). Production logs no such line. A stream made with
`TradeSmartStream.fromClient(client, listener)` uses the client's environment;
`TradeSmartStream.fromEnv(...)` follows the same rules as the client (see **Streams** above).

A ready-to-run check is in
[`examples/SandboxCheck.java`](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/examples/SandboxCheck.java):
it prints the environment, your profile name and cash, one quote and up to three live ticks (it waits
up to 30 s; a quiet sandbox is not a failure), and places no order. Run it after `login --sandbox`:

```bash
java -jar tradesmart-2.3.0.jar login --sandbox
java -cp tradesmart-2.3.0.jar:slf4j-api-2.jar SandboxCheck.java
```

## Go live

1. In the code, change `apiEnvironment(ApiEnvironment.SANDBOX)` to
   `apiEnvironment(ApiEnvironment.PRODUCTION)` (do not just delete it): a `TRADESMART_ENVIRONMENT=sandbox`
   left in a profile, `.env` file or job is then refused at start-up ("remove one") instead of quietly
   keeping the program in the sandbox. Unset `TRADESMART_ENVIRONMENT` (or set it to `production`), and
   remove any `baseUrl`, `wsUrl` or `authorizeUrl` you set by hand. Build the production client from a
   default `ClientConfig.builder()`, not from a sandbox client's `config().toBuilder()`: a sandbox
   client's config holds the sandbox addresses, and reusing it keeps them even if you change its
   `apiEnvironment` to `PRODUCTION` (or clear it). Such a client logs the WARN `environment 'production'
   uses the sandbox host in base_url; for the sandbox set environment sandbox; for production build the
   client from a default config, not from a sandbox client's config` on the `tradesmart` logger.
2. Log in to production with `java -jar tradesmart-2.3.0.jar login`: your production Client ID and your
   production App Key and Secret Key, from the API dashboard (see [Getting started](getting-started.md),
   step 1). The first line must not say `SANDBOX` (if it does, `TRADESMART_ENVIRONMENT` is still set to
   `sandbox`), and the line
   `Logged in as <NAME> (<ID>).` (not `Logged in to the SANDBOX ...`) shows your production Client ID.
3. Check `client.apiEnvironment()` is `PRODUCTION` and `client.config().baseUrl()` is the production
   address (the default, on the host `v2api.tradesmartonline.in`).

Nothing else changes: the same calls and the same rules apply. Your sandbox login stays in
`sandbox-token.json` and is never used by a production client; the `TRADESMART_SANDBOX_*` variables may
stay set, since production never reads them. `java -jar tradesmart-2.3.0.jar logout --sandbox
--forget-keys` removes the sandbox login and the saved sandbox keys if you no longer need them. Run a
live program on a small quantity first: the sandbox cannot tell you everything a real market does.

## Production and the sandbox together

One program can hold a production client and a sandbox client at the same time (so can two programs).
The environment belongs to the client, not to the process:

- **Hosts.** Each client sends its requests to its own host: the production client to the production
  address, the sandbox client to `ClientConfig.SANDBOX_BASE_URL`.
- **Login.** Each reads its own saved login (`token.json` and `sandbox-token.json`) and its own
  variables (`TRADESMART_*` and `TRADESMART_SANDBOX_*`); a token of one is never sent to the other, as
  long as neither client has addresses set by hand or copied from the other's config.
- **Rate limits.** Each client has its own limiters, so calls on one never use up the other's allowance.
- **Instruments.** Both read the same instrument list: the sandbox uses production's script master, so
  trading symbols and instrument tokens are the same in both.

Name the environment in each client's config, not with `TRADESMART_ENVIRONMENT`. That variable
applies to every `fromEnv()` call in the process, so on a client that does not name its environment it
would turn production into the sandbox (_illustrative_):

```java
ClientConfig productionConfig =
    ClientConfig.builder().apiEnvironment(ApiEnvironment.PRODUCTION).build();
ClientConfig sandboxConfig = ClientConfig.builder().apiEnvironment(ApiEnvironment.SANDBOX).build();
try (TradeSmart production = TradeSmart.fromEnv(productionConfig);
    TradeSmart sandbox = TradeSmart.fromEnv(sandboxConfig)) {
  System.out.println(production.apiEnvironment() + " " + sandbox.apiEnvironment()); // PRODUCTION SANDBOX
}
```

With both environments named, a stray `TRADESMART_ENVIRONMENT=sandbox` cannot move the production
client: it is refused with a `ConfigurationException` ("remove one"), so the program stops before
anything is sent instead of trading in the wrong place. Unset the variable to run it. Build each client
from its own `ClientConfig.builder()`, never from the other client's `config()`, which holds the other
environment's addresses.

## How the sandbox differs

- **Fills.** Orders are accepted, but an order fills only against a matching opposite order on the
  sandbox, so fills are not guaranteed and can differ from the live market: an order may stay
  unfilled, and a LIMIT order far from the market may fill.
- **Modifies.** An `Ok` on `modifyOrder(...)` acknowledges the request; it does not prove the change was
  applied. Confirm a modify with `orderHistory(...)` or the order's row in `orders()`.
- **Hours.** The sandbox is not available from 05:00 to 07:30 IST every day. Run tests and
  scheduled jobs outside that window.
- **Market feeds.** The NSE and BSE feeds are available during each exchange's market hours.
- **Positions.** Carry-forward positions are not kept: the end-of-day and beginning-of-day
  processes clear them, so the next day's positions do not include them.
- **Order types.** `MARKET` and `SL-MKT` orders are refused for API orders. Use `LIMIT` and `SL-LMT`.
- **Quote limit.** The sandbox may refuse quote calls above 120 a minute. The SDK does not keep you
  under that: its own limit allows up to 1000 quotes a minute, and the sandbox's refusal arrives as a
  plain `APIException` saying the limit is exceeded. `optionChainSnapshot(...)` makes 1 + 4 × `count`
  requests (one option-chain call, then one quote per contract) and lists every contract whose quote
  was refused in `missing()`, so in the sandbox use a small `count`, call it at most once a minute, and
  check `missing()` before trusting the PCR or max pain.
- **Data.** Prices, quotes, market depth and candles may differ from production. Trading symbols and
  instrument tokens are the same (both use production's script master), but some contracts in that
  list may be unknown to the sandbox or have no prices there.
- **Account.** Your sandbox user id differs from your production Client ID, and the account limits are
  ₹10 lakh. The account's risk limits (for example a daily turnover limit) can refuse orders.
- **The SDK's own rules are the same.** The SDK treats the sandbox like production: it never retries a
  state-changing call (an unclear outcome is `OrderStatusUnknownException`), applies the same rate
  limits, validation, success rules and log redaction.

## Sandbox or offline broker

The two answer different questions.

| Item | Offline broker | Sandbox |
| --- | --- | --- |
| What answers | `OfflineBroker`, a local server inside your test | TradeSmart's sandbox systems |
| Needs | nothing: no account, keys or network | sandbox access, keys, a static IP, a network |
| Fills | whenever your test says | only against an opposite order |
| Failures | on demand: lost replies, rejections, dropped streams | whatever really happens |
| Use it for | fast unit tests, failure drills, CI | an end-to-end check against TradeSmart's real systems |

Keep both: the offline broker for the many fast tests and the drills a real server cannot produce on
cue, the sandbox for a final end-to-end run. See [Testing your code](testing.md).

## Versions

The sandbox switch needs the Java SDK **2.3.0** or later. Earlier versions have no `apiEnvironment`
setting and no `login --sandbox`, and they ignore `TRADESMART_ENVIRONMENT` and the
`TRADESMART_SANDBOX_*` variables: with an earlier version, setting the variable leaves the program in
production. A sandbox login made with a newer SDK's command does not change that. Check the version in
your build file and keep the start-up check of `client.apiEnvironment()` in
programs that place orders (see [Switch your code](#switch-your-code)).
