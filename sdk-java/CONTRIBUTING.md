# Contributing to the Java SDK

Thanks for helping. The SDK lives in `sdk-java/`. It implements the behaviour contract in
`specifications/`, the same one the
[Python](https://github.com/trade-smart/TradeSmart-Python-SDK) and
[JavaScript](https://github.com/trade-smart/TradeSmart-JavaScript-SDK) SDKs follow, and passes the
same conformance vectors.

**Everything runs in Docker from `sdk-java/`.** Never install a JDK, Maven or packages on your
computer for this project. The Maven repository lives in a named Docker volume, filled once by the
`deps` service (the only build service with a network); the test services run without a network
(loopback only). In Git Bash on Windows, prefix the commands with `MSYS_NO_PATHCONV=1`.

```bash
docker compose build                                   # once, and after Dockerfile changes
docker compose run --rm deps                           # once, and after pom.xml changes (fills the Maven cache)
docker compose run --rm dev ./mvnw -o clean verify     # unit, conformance and integration tests, coverage, Javadoc, package (JDK 25)
docker compose run --rm dev ./mvnw -o spotless:check   # format check (spotless:apply formats)
docker compose run --rm dev ./mvnw -o -Perrorprone -DskipTests compile   # Error Prone + NullAway, the strict check
docker compose run --rm dev sh scripts/package-check.sh   # after package: jar, module, POM and SBOM checks
docker compose run --rm jdk17 ./mvnw -o test           # the Java 17 floor; also jdk21 and jdk27
docker compose run --rm dev ./mvnw -o test -Dtest='DocsCompileTest'      # one test class
```

The JDK 17, 21 and 27 services build into `target/jdk17`, `target/jdk21` and `target/jdk27`, so
they never reuse the `dev` service's classes. To build the jar for your own project:
`docker compose run --rm dev ./mvnw -o -DskipTests package` writes `target/tradesmart-2.2.0.jar`.

## Gates before a change is done

1. `spotless:check` passes.
2. The Error Prone compile (`-Perrorprone -DskipTests compile`) passes.
3. `clean verify` passes on `dev`, and `test` on `jdk17`, `jdk21` and `jdk27`. It also checks the
   coverage floors (line and branch), which are raised over time and never lowered.
4. After `clean verify` (which packages), the package check passes:
   `docker compose run --rm dev sh scripts/package-check.sh`.
5. If you changed `specifications/`, the behaviour contract shared with the
   [Python](https://github.com/trade-smart/TradeSmart-Python-SDK) and
   [JavaScript](https://github.com/trade-smart/TradeSmart-JavaScript-SDK) SDKs, say so in the pull
   request: the change must hold for those SDKs too.

The default test run allows no network except loopback and points the saved login and cache folders
at an empty temporary folder. The live suite is opt-in and read-only
(`TRADESMART_LIVE_TESTS=1 docker compose run --rm live ./mvnw -o test -Plive`; it runs serially;
observations go to the gitignored `.live-results/`). Tests that place orders need their own opt-ins
and a designated test account, are never part of a default run, and must never use a funded
account.

## Rules

- **Only what the documentation specifies.** Never invent endpoints, fields or behaviour; the contract
  in `specifications/sdk-behaviour.md` is the source of truth, and the Python SDK decides where it is
  silent. A deliberate difference goes into `docs/deviations.md` with its reason.
- **Orders are never retried.** `PlaceOrder`, `PlaceMultiOrder`, `ModifyOrder`, `CancelOrder`,
  `ExitSNOOrder`, `GenAcsTok`, the GTT writes and the iceberg writes. An ambiguous outcome is
  `OrderStatusUnknownException`.
- **No `double` on the money path.** Prices, money and volumes are `BigDecimal`; no number in a
  response is read through a `double`.
- **Never log or store secrets.** Tokens, secret keys, checksums and codes never appear in a log, an
  exception or a fixture. Tests use synthetic values only; no real account id anywhere.
- **Models are generated.** Edit `specifications/models.json`, then regenerate with
  `docker compose run --rm dev java scripts/GenModels.java ../specifications/models.json src/main/java`; a test fails when the generated code is
  stale.
- **Documentation is tested.** Every fenced `java` block in `README.md` and `docs/` and every file in
  `examples/` must compile (`DocsCompileTest`). Examples that place orders are marked for a test
  account, are a dry run without `--place`, carry a `tag`, and use a LIMIT price far from the
  market; never MARKET.
- No other broker's name in any file, and nothing shaped like a token (`PublicTextTest`).
- **Every public type carries `@since`** (the release that added it) in its Javadoc, and so does
  every public method added after that type's release (`PublicSurfaceTest` checks the types).
- The library never writes to `System.out` or `System.err`; it logs through SLF4J.
- No runtime dependency beyond `slf4j-api` and `jspecify` (the build enforces it).

## Pull requests

- Keep changes focused and explain the reason for them.
- Add or update tests, the docs and `CHANGELOG.md`.
- Be kind: see the [code of conduct](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/CODE_OF_CONDUCT.md).

Report security issues privately as described in
[SECURITY.md](https://github.com/trade-smart/TradeSmart-Java-SDK/blob/main/SECURITY.md).
