# The login command

The SDK's jar is also a command: `java -jar tradesmart-2.3.0.jar` logs you in once a day and saves
the day's access token, so that `TradeSmart.fromEnv()` finds it. It writes the same files as
every other TradeSmart SDK's login command (Python, JavaScript, .NET, Go and Rust): the same
folder, names and format, so one login serves every SDK. No other jar is needed (SLF4J is not used by
the command).

```bash
java -jar tradesmart-2.3.0.jar login        # the default command: no command does the same
java -jar tradesmart-2.3.0.jar token-path   # print the token file's path
java -jar tradesmart-2.3.0.jar logout       # delete the saved login
java -jar tradesmart-2.3.0.jar --help       # every option
```

You need your Client ID, the App Key and the Secret Key of your API app, and
`http://127.0.0.1:8080/callback` registered as the Redirect URL
([Get API access](getting-started.md#1-get-api-access)).

## The sandbox

`--sandbox` (on `login`, `token-path` and `logout`; or `TRADESMART_ENVIRONMENT=sandbox`) works against
TradeSmart's sandbox instead of your live account: its login page, `sandbox-token.json`,
`sandbox-credentials.json` and only the `TRADESMART_SANDBOX_*` variables. It never saves over or removes
a production login, and the other way round. The command's first line says `SANDBOX: ...`, and a first
login with no saved keys shows how to ask TradeSmart for sandbox access instead of the account-opening
line. `--sandbox` together with `TRADESMART_ENVIRONMENT=production` is a usage error (exit code `2`).
See [The sandbox](sandbox.md).

## What `login` does

1. Asks for what it does not have (Client ID, App Key, Secret Key; the Secret Key is typed without
   echo). On a computer with no saved login and no saved keys it first shows where to open an
   account.
2. Opens the TradeSmart login page in your browser and waits up to 120 seconds on `127.0.0.1:8080`
   for the redirect to `/callback`. The first valid code wins and is exchanged once; a later
   redirect gets HTTP 409 "Login already received".
3. If no browser can be opened, the port is busy, the wait runs out or you pass `--no-browser`, it
   prints the URL and asks you to paste the code or the whole redirect URL. This is a fallback: on a
   machine with a browser the login completes by itself.
4. Checks that the token belongs to the Client ID you asked for (TradeSmart has no OAuth `state`),
   and saves nothing if it does not.
5. Saves the login and prints the name, the Client ID and the expiry (IST). The token is valid until
   the next 06:00 IST.

The callback answers only a request whose `Host` header names `127.0.0.1`, `localhost`, `[::1]` or the
listen host (else 400 `Bad request.`), and refuses one that is not a browser page navigation
(`Sec-Fetch-Mode` not `navigate` or `Sec-Fetch-Dest` not `document`) without using up the code. If
something is already listening on the port, the command says so, opens no browser and asks for the
code. Server text it prints (account name, user id, failure reasons) has control characters replaced
by spaces; the account name, user id and account-mismatch line are also cut at 500 code points.

It never prints or logs the token, the Secret Key, the checksum or the code. Exit codes: `0`
success, `1` the login failed or was cancelled, `2` a usage or configuration error.

**Ctrl-C** cancels the command ("Cancelled.", exit code `1`). If you press it while the token or the
keys are being written, the command waits for the save to finish first, so no temporary file holding
a secret is left behind; that wait has no time limit, so a disk write that hangs keeps the command
waiting.

## Options

| Option | Applies to | What it does |
| --- | --- | --- |
| `--token-file PATH` | all | Use this token file instead of `TRADESMART_TOKEN_FILE` (`TRADESMART_SANDBOX_TOKEN_FILE` with `--sandbox`) or the per-user default |
| `--sandbox` | all | Use the TradeSmart sandbox, not your live account: its login page, token file, saved keys and variables |
| `--client-id ID` | login | Your Client ID (else `TRADESMART_CLIENT_ID`, with `--sandbox` `TRADESMART_SANDBOX_CLIENT_ID`, else a prompt) |
| `--client-id ID` | logout | Only with `--forget-keys` (else a usage error): forget only this Client ID's keys. No environment variable or prompt is read |
| `--app-key KEY` | login | Your App Key. Prefer `TRADESMART_APP_KEY` (`TRADESMART_SANDBOX_APP_KEY` with `--sandbox`) or the prompt: command-line arguments are visible to other local users |
| `--port PORT` | login | The port of the redirect URL (1 to 65535, default 8080); it must match the registered Redirect URL |
| `--listen-host IP` | login | The IPv4 address the callback server binds (default `127.0.0.1`); see Docker below |
| `--no-browser` | login | Do not open a browser or listen: print the URL and ask for the code |
| `--no-save-keys` | login | Do not save the keys typed at the prompt (or given with `--app-key`) |
| `--forget-keys` | logout | Also remove the saved keys: of `--client-id` only, or of every Client ID without it |

The Secret Key comes only from `TRADESMART_SECRET_KEY`, the saved keys or the no-echo prompt, never
from an option. `--listen-host` accepts IPv4 addresses only: an IPv6 address or a host name is a
usage error (exit code `2`).

## The saved login

The token goes to `TRADESMART_TOKEN_FILE`, else `%APPDATA%\tradesmart\token.json` on Windows, else
`$XDG_CONFIG_HOME/tradesmart/token.json` (fallback `~/.config/tradesmart/token.json`); `token-path`
prints it. It is created readable only by you (a `0700` folder and a `0600` file on Linux and macOS)
and replaced atomically. When you log in to another file with `--token-file`, the command prints how
to set `TRADESMART_TOKEN_FILE` so that `fromEnv()` reads it.

## Saved keys

So that the next login asks only for the browser step, the command saves your App Key and Secret
Key per Client ID.

- **Where:** `credentials.json` beside the token file in use (on Windows `%APPDATA%\tradesmart\`,
  else `~/.config/tradesmart/`, or beside `--token-file`).
- **What is saved:** only keys you typed at the prompt or gave with `--app-key`, and only after the
  token was saved; keys from environment variables are never saved. A failed save only warns.
- **Protection:** created with mode `0600` in a `0700` folder, replaced atomically. **It is not
  encrypted**: whoever can read the file can read the keys. On a shared or retired computer remove
  them with `java -jar tradesmart-2.3.0.jar logout --forget-keys`.
- **Keys changed on the dashboard?** A login with outdated saved keys fails; the command says the
  saved keys were used and shows the command that forgets them. Run it and log in again.
- **A damaged or unknown `credentials.json`** stops the login (exit code `2`) with a message naming
  the file, never its content, and the file is never overwritten. Entries another TradeSmart
  SDK wrote are read the same way and kept unchanged when the command saves keys.

| Command | Removes |
| --- | --- |
| `java -jar tradesmart-2.3.0.jar logout` | the saved login only; the saved keys stay |
| `java -jar tradesmart-2.3.0.jar logout --forget-keys --client-id ID` | the saved login and that Client ID's saved keys |
| `java -jar tradesmart-2.3.0.jar logout --forget-keys` | the saved login and the saved keys of every Client ID |

## Docker

From a clone of the repository's `sdk-java` folder, build the jar once and run the `login` service,
which publishes the callback port to your computer's loopback only:

```bash
docker compose run --rm deps                                  # once: fills the Maven cache
docker compose run --rm dev ./mvnw -o -q package -DskipTests
docker compose run --rm --service-ports login --client-id YOUR_CLIENT_ID
```

Inside the container the callback server listens on `0.0.0.0` (`--listen-host`) so the published
port reaches it; the Redirect URL stays `http://127.0.0.1:8080/callback`. The service keeps the login
(and the saved keys) in the `tradesmart-login` volume, shared with the compose projects of the other TradeSmart SDKs. Any `--listen-host` other than a
loopback address prints a warning.

For the [sandbox](sandbox.md), add `--sandbox` (with your sandbox user id):

```bash
docker compose run --rm --service-ports login --sandbox --client-id YOUR_SANDBOX_USER_ID
```

The container sees only the variables the compose file passes to it; the `login` service passes
`TRADESMART_ENVIRONMENT` and the sandbox client id, App Key, Secret Key and access token variables
(when set on your machine), as well as the production ones. A token-file variable names a path
inside the container, so leave `TRADESMART_TOKEN_FILE` and `TRADESMART_SANDBOX_TOKEN_FILE` unset
for the Docker login (the token goes to the Docker volume). The command asks for the sandbox App
Key and Secret Key (the prompts start with `Sandbox`); its first line says `SANDBOX:` when it runs
in the sandbox.

Only the `login` service passes `TRADESMART_ENVIRONMENT` and the sandbox variables. In the other
services (`dev`, `live`, ...), select the sandbox in the config (`apiEnvironment(ApiEnvironment.SANDBOX)`),
pass `--sandbox` to `logout` and `token-path`, or add `-e TRADESMART_ENVIRONMENT` (and the sandbox
variables, such as `-e TRADESMART_SANDBOX_CLIENT_ID`) to `docker compose run`.

## On the module path

`java -jar` runs the command on the class path, where every JDK module is available. The callback
server is the JDK's `com.sun.net.httpserver` (module `jdk.httpserver`), which the SDK's module
declares `requires static`: to run the command from the module path instead, add the module
yourself, for example
`java --add-modules jdk.httpserver -p tradesmart-2.3.0.jar:slf4j-api.jar -m in.tradesmartonline.sdk/in.tradesmartonline.sdk.cli.Main login`
(on Windows the module path separator is `;`, not `:`).
The clients, the streams and the offline broker never need it.

The JDK's server logs each request line, and with it the login code, at `DEBUG`. The command turns
that logger off through `java.util.logging`: a full JDK resolves the `java.logging` module on the
module path too, so the line above needs nothing more. A runtime image built without `java.logging`
logs through the JDK's console logger instead, which follows `-Djdk.system.logger.level`: when that
logger would write `DEBUG` lines, the command does not start the callback server, says why, and asks
you to paste the code.

## From code

`TradeSmart.fromEnv()` reads the saved login
([Configuration](configuration.md#environment-variables-and-the-saved-login)). When it finds none or
an expired one, the error tells you to run the login command. To log in from your own program, for
example a web application, use `loginUrl()` and `generateSession()`
([Getting started](getting-started.md#your-own-login-flow)).
