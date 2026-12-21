# Security

What the SDK does to keep your access token, secret key and orders safe, and the JVM settings that
can undo it. The SDK masks secrets in everything it logs ([Logging](logging.md#secrets-are-masked));
the JDK's own diagnostics are outside that masking.

## JVM flags that print secrets

These JDK debugging properties write what the SDK sends, before any masking, to the JDK's own logs:

| Property | What it can print |
| --- | --- |
| `jdk.httpclient.HttpClient.log` with `headers`, `content`, `frames` or `all` | The request headers, so `Authorization: Bearer <your token>` |
| `javax.net.debug` (any value, also empty) | TLS debugging; values such as `all` dump the decrypted traffic: the token, the login checksum and code, order bodies and the stream's connect message |
| `jdk.internal.httpclient.debug` set to `true` | The HTTP client's internal debug output, which can include headers and bodies |
| `jdk.internal.httpclient.websocket.debug` set to `true` | The WebSocket client's internal debug output, which can include the stream's frames |

When one is set, the SDK logs one WARN per JVM and property on `tradesmart.transport` when the
first client or stream is built, naming the property (never its value, never a token):

```text
WARN tradesmart.transport - the JVM property javax.net.debug is set: TLS debugging may print the access token and other secrets; remove it outside debugging
```

The list is not exhaustive: other JVM or logging switches (a logging framework set to trace the
JDK's own loggers, an agent) can print traffic too.

The SDK does not change or clear these properties: a library must not change JVM-wide settings, and
you may want them while debugging. Use them only on a test account, and never keep their output.
`jdk.httpclient.HttpClient.log=errors` or `requests` prints no headers and gives no warning.

## Plain `http://` and `ws://` URLs

`baseUrl`, `wsUrl`, `authorizeUrl` and `scriptMasterBaseUrl` accept `http://` and `ws://`, as in the
other TradeSmart SDKs, so tests can talk to a local server such as the
[offline broker](testing.md). Over a plaintext URL, traffic is unencrypted and can be read or
changed on the way:

| Setting | What travels over it |
| --- | --- |
| `baseUrl` | The access token, your orders and the login's checksum and code |
| `wsUrl` | The access token, market data and order updates |
| `authorizeUrl` | The login page you open from `loginUrl` (the SDK never fetches it) |
| `scriptMasterBaseUrl` | The instrument lists (no token; a changed list gives wrong instruments) |

When such a URL's host is not loopback, the SDK logs one WARN per setting and URL on
`tradesmart.transport` when the configuration is built (up to 64 distinct setting and URL pairs per
JVM, then every time; a configuration that fails validation logs nothing), saying what that setting
exposes:

```text
WARN tradesmart.transport - base_url uses plaintext http:// to a host that is not loopback: the access token, orders and login codes would be sent unencrypted; use https://
WARN tradesmart.transport - script_master_base_url uses plaintext http:// to a host that is not loopback: the instrument lists would be downloaded unencrypted and could be changed in transit; use https://
```

Loopback is the literal host `localhost`, an address `127.x.x.x` or `[::1]`; no name is looked up.
The message names the setting, never the URL. The default URLs are all `https://` and `wss://`.

## Input limits

A broken or hostile server (or a proxy you trust that intercepts TLS) must not be able to exhaust
the JVM's memory with one reply:

- **Stream messages** are at most `maxStreamMessageBytes` UTF-8 bytes, all fragments of one message
  together (default 1 MiB, `1048576`; any value `>= 1`). A larger message closes that connection
  with one WARN on `tradesmart.stream` naming the limit, never the content:

  ```text
  WARN tradesmart.stream - WebSocket message over max_stream_message_bytes (1048576 bytes); closing the connection
  ```

  The stream then reconnects and resubscribes as after any other lost connection. A connection that
  held for 2 × `heartbeatInterval` refills the reconnect budget (`reconnectMaxAttempts`) as usual,
  also when it ends on an oversized message: such a connection is healthy, however it ended.
  Oversized drops are also counted in a row, with no healthy connection between them: a healthy
  connection restarts the count (at 1 if it ended on an oversized message itself), and each
  connection dropped for an oversized message before it held adds one. When the count reaches
  `reconnectMaxAttempts` (20 when `reconnectMaxAttempts` is `null`, unlimited) on such a drop, the
  stream ends with `reconnect attempts exhausted` and one more WARN:

  ```text
  WARN tradesmart.stream - a message over max_stream_message_bytes closed 20 connection(s) in a row; ending the stream
  ```

  So oversized messages that come after healthy periods never end the stream, and a server that
  sends one right after every connect does. With `reconnectMaxAttempts(1)`, one such immediate
  oversized drop ends it.
- **Response bodies** are at most `maxResponseBytes` bytes (default 64 MiB, `67108864`; REST calls
  and script-master downloads). A longer body is abandoned while it is read: an order write is
  `OrderStatusUnknownException` (it may have been executed; never resent), a read is a
  `NetworkException` that is not retried. The message names the setting and its value, never the
  body. While the body is collected, up to about twice the limit is held for a moment.
- **The script master** may unzip to at most 512 MiB, all the members read counted together (the
  skipped ones too), else `ResponseParseException`; nothing is saved
  ([Deviations](deviations.md#size-limits)).
- **JSON numbers** keep their exact text. A number becomes a `BigDecimal` (in `raw()`, `extra()`,
  error bodies and stream values) only when its written exponent lies within ±10 000; outside that
  it stays its original text (a `String`), so `1e999999999` is never expanded into a gigabyte of
  digits. A typed field (a price, a quantity) refuses such a number with the usual parse error. The
  SDK never writes a `BigDecimal` whose plain text would be over 65 536 characters as JSON.

## Token and keys files

The saved login (`token.json`, `sandbox-token.json`) and the saved keys (`credentials.json`,
`sandbox-credentials.json`) are written owner-only:

- **Linux and macOS:** the file is `rw-------` and a folder the SDK creates is `rwx------`. When
  the SDK's own folder (the default location's, `$XDG_CONFIG_HOME/tradesmart` or
  `~/.config/tradesmart`, as used without `TRADESMART_TOKEN_FILE`) already exists, belongs to you
  and is open to group or others, the save drops the group and other bits (your own bits, setgid
  and sticky stay), with one INFO on `tradesmart`. Any other folder (for example your home folder
  with `TRADESMART_TOKEN_FILE=~/token.json`, a folder shared with a group on purpose, or another
  folder that happens to be named `tradesmart`), the SDK's folder when it is a symbolic link (a
  change would reach the folder it points to), or the SDK's folder owned by someone else, is never
  changed: when group or others can access it, the SDK logs one WARN per folder per run of your
  program (up to 64 distinct folders, then every time), asking you to restrict it with `chmod 700`. When the folder's permissions cannot be
  read or changed, the save logs one WARN and goes on. Every message names the folder's last
  segment only.
- **Windows (NTFS):** the file gets an ACL granting full control to the user running the SDK and,
  when it differs, to the file's owner (an elevated process can make `Administrators` the owner),
  with no other and no inherited entries. A token file outside `%APPDATA%` (for example in a shared
  folder) is therefore not readable by other users. A permission change pushed down from the parent
  folder later can add entries back; the next save removes them. When the ACL cannot be set, the
  save logs one WARN and goes on.
- **A drive or share with neither** (for example a FAT drive, or a network share without ACLs; the
  check is made on the file's own drive) gets one WARN on `tradesmart` per save, and the file is
  written as before.

## More

- Secrets in logs and exceptions: [Logging](logging.md#secrets-are-masked).
- Orders are never sent twice, and the JVM setting that could: [Configuration](configuration.md#connections-and-the-jvm).
