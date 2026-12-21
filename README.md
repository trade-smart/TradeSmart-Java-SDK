# TradeSmart SDK for Java

The official Java SDK for the [TradeSmart API V2](https://apidocs.tradesmartonline.in/v2/), from
TradeSmart Fintech Securities Limited. Log in, read your account, find instruments, place and manage
orders, stream live prices and order updates, compute option Greeks and analytics, and test your
strategy against an offline broker, from Java 17 or newer (Kotlin and Scala too). Version **2.3.0**.
**TradeSmart SDK behaviour 2.0 — full.**

## Install

Maven coordinates `in.tradesmartonline:tradesmart:2.3.0` (Java 17 or newer):

```xml
<dependency>
  <groupId>in.tradesmartonline</groupId>
  <artifactId>tradesmart</artifactId>
  <version>2.3.0</version>
</dependency>
```

You need a TradeSmart account and an API app (App Key and Secret Key), which you create yourself,
free, on the [TradeSmart web platform](https://web.tradesmartonline.in/api). Register your static
IP, and `http://127.0.0.1:8080/callback` as the Redirect URL.

No TradeSmart account yet? [Open one online](https://signup.tradesmartonline.in/?utm_source=JavaSDK&utm_medium=Organic&utm_campaign=SDK_Open_Demat&utm_content=readme&channel=Organic&platform=web).

## Quick start

Log in once a day (the token is valid until 06:00 IST) with `java -jar tradesmart-2.3.0.jar login`
(every TradeSmart SDK's login command saves the same login), or set `TRADESMART_CLIENT_ID`
and `TRADESMART_ACCESS_TOKEN`
([details](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/docs/getting-started.md#3-log-in-once-a-day)).
Then (_illustrative_):

```java
try (TradeSmart client = TradeSmart.fromEnv()) { // uses the saved login
  System.out.println(client.profile().userId());
  System.out.println(client.margins().cash());
}
```

Try it first in the
[sandbox](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/docs/sandbox.md)
(TradeSmart's test environment): `java -jar tradesmart-2.3.0.jar login --sandbox`.

## Next steps

- **[Your first order in 10 minutes](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/docs/getting-started.md)**:
  API access, login, and a first order placed, checked, modified and cancelled.
- **[User guide](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/sdk-java/docs/README.md)**:
  orders, streaming, instruments, option Greeks and analytics, the login command, the sandbox
  (TradeSmart's test environment), testing with the offline broker, errors, configuration, threads
  and reference.
- **[Examples](https://github.com/trade-smart/TradeSmart-Java-SDK/tree/main/sdk-java/examples)**:
  runnable programs.
- **[`docs/`](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/docs/README.md)**:
  language-neutral documentation.
- **[`specifications/`](https://github.com/trade-smart/TradeSmart-Java-SDK/tree/main/specifications)**:
  the behaviour contract, conformance vectors and fixtures every TradeSmart SDK follows.

## Repository layout

| Folder | What is in it |
| --- | --- |
| [`sdk-java/`](https://github.com/trade-smart/TradeSmart-Java-SDK/tree/main/sdk-java) | The SDK: source, tests, user guide, examples |
| [`specifications/`](https://github.com/trade-smart/TradeSmart-Java-SDK/tree/main/specifications) | The language-neutral behaviour contract, vectors and fixtures |
| [`docs/`](https://github.com/trade-smart/TradeSmart-Java-SDK/tree/main/docs) | Language-neutral documentation |

## Support

- Bugs and questions: [GitHub issues](https://github.com/trade-smart/TradeSmart-Java-SDK/issues).
- Security issues: [SECURITY.md](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/SECURITY.md).
- Account and API access: `support@tradesmartonline.in`.
- Contributing: [CONTRIBUTING.md](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/CONTRIBUTING.md).

## Licence

Apache License 2.0, see [LICENSE](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/LICENSE)
and [NOTICE](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/NOTICE).
Copyright (c) 2026 TradeSmart Fintech Securities Limited.
