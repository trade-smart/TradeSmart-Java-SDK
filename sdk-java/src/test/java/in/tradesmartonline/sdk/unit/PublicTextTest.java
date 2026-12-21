package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.conformance.VectorFiles;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * Everything under {@code sdk-java/} is public: no file (and no file name) names another broker, a
 * path of the monorepo's private material, a non-production TradeSmart host, or holds anything
 * shaped like a token or key. The secret shapes are the public export's (long hex, JWT, private
 * key, long mixed-case base64, and a long letters-and-digits run on a line naming a credential).
 * The words searched for are spelled in pieces so that this file passes its own scan.
 */
class PublicTextTest {

  private static final Set<String> SKIPPED_DIRS = Set.of("target", ".live-results", ".git");

  /** Binary files that may exist (by path); every other file must be UTF-8 text. */
  private static final Set<String> BINARY_ALLOWED = Set.of(".mvn/wrapper/maven-wrapper.jar");

  private static final Pattern BROKER =
      Pattern.compile(
          "\\b("
              + String.join(
                  "|", "zero" + "dha", "ki" + "te", "dh" + "an", "dh" + "anhq", "up" + "stox")
              + ")\\b",
          Pattern.CASE_INSENSITIVE);
  private static final List<String> PRIVATE_PATHS =
      List.of("inter" + "nal/", "inter" + "nal\\", "." + "superpowers");
  private static final Pattern PRIVATE_HOST =
      Pattern.compile("kam" + "bala" + "-u" + "at", Pattern.CASE_INSENSITIVE);

  /**
   * The one exception (the sandbox switch): the three exact addresses of {@link
   * ClientConfig#SANDBOX_BASE_URL}, {@link ClientConfig#SANDBOX_WS_URL} and {@link
   * ClientConfig#SANDBOX_AUTHORIZE_URL}, letter case ignored, with no letter, digit, {@code +},
   * {@code .} or {@code -} before the scheme. Like the public export's check, a line is clean of
   * the host when every match lies inside one of them and each is followed by at most one {@code /}
   * and an allowed ending ({@link #endsTheUrl}); anything else (another path, a bare host, the host
   * beside an allowed URL) stays refused. The host is never written here: it is read from the
   * constants.
   */
  private static final Pattern SANDBOX_URL =
      Pattern.compile(
          "(?<![A-Za-z0-9+.\\-])(?:"
              + Stream.of(
                      ClientConfig.SANDBOX_BASE_URL,
                      ClientConfig.SANDBOX_WS_URL,
                      ClientConfig.SANDBOX_AUTHORIZE_URL)
                  .map(
                      url ->
                          Pattern.quote(
                              url.endsWith("/") ? url.substring(0, url.length() - 1) : url))
                  .collect(Collectors.joining("|"))
              + ")/?",
          Pattern.CASE_INSENSITIVE);

  private static final String URL_MARKS = ".,;:!)]'";

  /** An internal review-ruling id, which the public export refuses (its PROCESS_ID_RE). */
  private static final Pattern PROCESS_ID =
      Pattern.compile("\\bru" + "lings?\\s+[A-Z]\\d+\\b", Pattern.CASE_INSENSITIVE);

  /**
   * A pointer into the monorepo's private material, which the public repository lacks: a section or
   * the whole of the design document, the master plan, the original brief and the agent files (the
   * public export's FORBIDDEN_PATTERNS), and a path ending in the private folder's name.
   */
  private static final Pattern PRIVATE_DOC =
      Pattern.compile(
          String.join(
              "|",
              "\\bdes" + "ign §",
              "\\bdes" + "ign spec",
              "pl" + "ot\\.md",
              "Master" + "_Prompt",
              "CLA" + "UDE\\.md",
              "\\.cla" + "ude/",
              "(?<![\\w-])inter" + "nal(?=[)\\]`\"'>])"),
          Pattern.CASE_INSENSITIVE);

  /**
   * A label of the plan the SDK was built by (a task number, a phase, a round of fixes, a numbered
   * review focus), which means nothing to a reader of the public repository. A camelCase name has
   * no space, so a test named after a round trip or a phase never matches.
   */
  private static final Pattern PLAN_WORDING =
      Pattern.compile(
          String.join(
              "|",
              "\\bTa" + "sk \\d+\\b",
              "(?i:\\bpha" + "se [12]b?\\b)",
              "(?i:\\bfix " + "round)",
              "(?i:\\bRev" + "iew Focus \\d)"));

  /** A line break with the indentation and comment marker of the next line (a wrapped comment). */
  private static final Pattern LINE_BREAK =
      Pattern.compile("[ \\t]*\\R[ \\t]*(?:(?:\\*|//|#)[ \\t]*)?");

  /** "Today" in the JVM's zone: a trading day is an IST day (docs/instruments.md). */
  private static final String JVM_TODAY = "LocalDate.now" + "()";

  private static final Pattern KEYWORD =
      Pattern.compile(
          "bearer|authorization|susertoken|jkey|acc(?:ess)?[_-]?token|refresh[_-]?token|"
              + "auth[_-]?token|session[_-]?token|api[_-]?key|app[_-]?key|private[_-]?key|secret|"
              + "checksum|passw(?:or)?d|credential",
          Pattern.CASE_INSENSITIVE);
  private static final Pattern WEAK_KEYWORD =
      Pattern.compile("token|key", Pattern.CASE_INSENSITIVE);
  private static final Pattern KEYED_RUN = Pattern.compile("(?<![A-Za-z0-9+/])[A-Za-z0-9+/]{20,}");
  private static final Pattern HEX_RUN =
      Pattern.compile("(?<![A-Za-z0-9])[0-9A-Fa-f]{32,}(?![A-Za-z0-9])");
  private static final Pattern B64_RUN =
      Pattern.compile("(?<![A-Za-z0-9+/_-])[A-Za-z0-9+/_-]{40,}={0,2}");
  private static final Pattern JWT = Pattern.compile("\\beyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}");
  private static final Pattern PRIVATE_KEY =
      Pattern.compile("-----BEGIN [A-Z ]*PRIVATE " + "KEY-----");

  /** Maven Wrapper's published SHA-256 sums of the Maven and wrapper downloads: public hashes. */
  private static final Pattern WRAPPER_SUM = Pattern.compile("^(?:distribution|wrapper)Sha256Sum=");

  /** A Dockerfile base image pinned by digest ({@code FROM image:tag@sha256:<hex> [AS name]}). */
  private static final Pattern DOCKER_FROM_DIGEST =
      Pattern.compile(
          "FROM\\s+[a-z0-9][a-z0-9._/-]*:[A-Za-z0-9._-]+@sha256:[0-9a-f]{64}"
              + "(?:\\s+AS\\s+[A-Za-z0-9_.-]+)?\\s*");

  @Test
  void noPublicFileNamesPrivateMaterialOrHoldsASecret() throws Exception {
    Set<String> verified = verifiedChecksums();
    List<Path> files = files();
    assertThat(files).as("files scanned").hasSizeGreaterThan(100);
    List<String> problems = new ArrayList<>();
    for (Path file : files) {
      String rel = Path.of(".").relativize(file).toString().replace('\\', '/');
      checkText(rel, "file name", rel, problems, verified, false);
      if (BINARY_ALLOWED.contains(rel)) {
        continue;
      }
      String text = utf8(Files.readAllBytes(file));
      if (text == null) {
        problems.add(rel + ": not UTF-8 text (binary files are not allowed here)");
        continue;
      }
      String[] lines = text.split("\n", -1);
      for (int i = 0; i < lines.length; i++) {
        checkText(rel, "line " + (i + 1), lines[i], problems, verified, true);
      }
      if (planLabelAcrossLines(text)) {
        problems.add(rel + ": uses a label of the build plan, cut by a line break");
      }
    }
    assertThat(problems).isEmpty();
  }

  /** Whether a label of the build plan appears once wrapped lines are joined. */
  private static boolean planLabelAcrossLines(String text) {
    return PLAN_WORDING.matcher(LINE_BREAK.matcher(text).replaceAll(" ")).find();
  }

  @Test
  void noPublicExampleTakesTodayInTheJvmZone() throws Exception {
    List<String> problems = new ArrayList<>();
    for (Path file : files()) {
      String rel = Path.of(".").relativize(file).toString().replace('\\', '/');
      boolean shown =
          rel.startsWith("src/main/")
              || rel.startsWith("docs/")
              || rel.startsWith("examples/")
              || rel.equals("README.md");
      if (shown && Files.readString(file, StandardCharsets.UTF_8).contains(JVM_TODAY)) {
        problems.add(rel + ": use LocalDate.now(ZoneId.of(\"Asia/Kolkata\"))");
      }
    }
    assertThat(problems).isEmpty();
  }

  @Test
  void theScanCatchesEachKind() {
    Set<String> none = Set.of();
    List<String> problems = new ArrayList<>();
    checkText("x", "1", "see " + "Ki" + "te Connect", problems, none, true);
    checkText("x", "2", "../" + "inter" + "nal/notes.txt", problems, none, true);
    checkText("x", "3", "https://" + "kam" + "bala-uat.example/", problems, none, true);
    checkText("x", "4", "token: " + "0123456789abcdef".repeat(4), problems, none, true);
    checkText("x", "5", "access_token=Abc123def456" + "Ghi789jkl0", problems, none, true);
    checkText("x", "6", "eyJhbGciOiJIUzI1NiJ9" + ".eyJzdWIiOiIxIn0", problems, none, true);
    checkText("x", "6b", "an enum is sent as its wire code (Ru" + "ling R9)", problems, none, true);
    assertThat(problems).hasSize(7);

    List<String> clean = new ArrayList<>();
    checkText("x", "7", "client.placeOrder(params) // a test account only", clean, none, true);
    checkText("x", "8", "accessToken(\"test-access-token\")", clean, none, true);
    checkText(
        "x",
        "9",
        "  void aReadIsRetriedOnA503AndAStateChangingRequestIsNot() {",
        clean,
        none,
        true);
    checkText(
        "x", "10", "maven/wrapper/maven-wrapper/3.3.4/maven-wrapper-3.3.4.jar", clean, none, true);
    checkText(
        "x", "11", "  void allows1000SubscriptionsAndRefuses1001AKeyInBoth() {", clean, none, true);
    assertThat(clean).isEmpty();
  }

  /** The three sandbox addresses are the only allowed use of the private host (the switch). */
  @Test
  void theSandboxAddressesAreTheOnlyAllowedUseOfThePrivateHost() {
    String base = ClientConfig.SANDBOX_BASE_URL;
    String ws = ClientConfig.SANDBOX_WS_URL;
    String authorize = ClientConfig.SANDBOX_AUTHORIZE_URL;
    String host = java.net.URI.create(base).getHost();
    String wsPlain = ws.substring(0, ws.length() - 1);
    List<String> allowed =
        List.of(
            base,
            base + "/",
            ws,
            wsPlain,
            authorize,
            base.toUpperCase(java.util.Locale.ROOT),
            "see " + base + " now",
            base + "\t",
            "`" + base + "`",
            "<" + base + ">",
            base + ":",
            base + ".",
            base + ").",
            base + ",",
            base + ";",
            base + "!",
            "[" + base + "]",
            "\"" + base + "\"",
            "'" + base + "'",
            "'" + base + "';",
            "\\\"" + base + "\\\";",
            "(\"" + base + "\")",
            "'" + base + "'\"",
            "  public static final String X = \"" + base + "\";",
            base + " and " + ws,
            base + "\r",
            base + ".\f",
            base + "\u000B and more");
    for (String line : allowed) {
      assertThat(namesPrivateHost(line)).as(line).isFalse();
    }
    List<String> refused =
        List.of(
            host,
            "see " + host,
            "https://" + host + "/",
            "https://" + host + "/NorenWClientAPIV2/PlaceOrder",
            base + "/PlaceOrder",
            base + "Other",
            base + "//",
            base + "?x=1",
            base + "#f",
            base + "@x",
            ws + "extra",
            ws + "*",
            authorize + "'x",
            "http://" + host + "/NorenWClientAPIV2",
            "https://" + host + ":8443/NorenWClientAPIV2",
            "https://x." + host + "/NorenWClientAPIV2",
            base + "\\",
            base + ";Other",
            base + "$x",
            base + "(x)",
            base + "..x",
            "'" + base + "'x",
            "'" + base + "'/PlaceOrder",
            "'" + base + "'.x",
            "\"" + base + "\".to_string()",
            base + "\\\"x",
            base + " " + host,
            "x" + base,
            "-" + base,
            "+" + base,
            "." + base,
            // Only ASCII case and white space count: a look-alike letter or space is no ending.
            "http\u017F" + base.substring(5),
            base + "\u00A0",
            base + "\u3000",
            base + "\u0085",
            base + "\u2028",
            base + "\u001C");
    for (String line : refused) {
      assertThat(namesPrivateHost(line)).as(line).isTrue();
    }
    List<String> problems = new ArrayList<>();
    checkText(host, "file name", host, problems, Set.of(), false);
    assertThat(problems).as("a file name never is allowed").hasSize(1);
  }

  /** A base image pinned by digest in the Dockerfile is a public reference; nothing else is. */
  @Test
  void aDockerfileBaseImageDigestIsNotASecret() {
    Set<String> none = Set.of();
    String digest = "0123456789abcdef".repeat(4);
    List<String> clean = new ArrayList<>();
    checkText(
        "Dockerfile",
        "1",
        "FROM eclipse-temurin:17-jdk@sha256:" + digest + " AS jdk17",
        clean,
        none,
        true);
    checkText("Dockerfile", "2", "FROM eclipse-temurin:25-jdk@sha256:" + digest, clean, none, true);
    assertThat(clean).isEmpty();

    List<String> lines =
        List.of(
            "FROM eclipse-temurin:17-jdk@sha256:" + digest + " " + digest,
            "# FROM eclipse-temurin:17-jdk@sha256:" + digest,
            "ENV TOKEN=" + digest);
    for (String line : lines) {
      List<String> problems = new ArrayList<>();
      checkText("Dockerfile", "3", line, problems, none, true);
      assertThat(problems).as(line).hasSize(1);
    }
    List<String> elsewhere = new ArrayList<>();
    checkText(
        "docs/a.md", "4", "FROM eclipse-temurin:17-jdk@sha256:" + digest, elsewhere, none, true);
    assertThat(elsewhere).hasSize(1);
  }

  /** Each pointer into private material fires on its own (one problem per line). */
  @Test
  void theScanCatchesEachPointerIntoPrivateMaterial() {
    Set<String> none = Set.of();
    List<String> lines =
        List.of(
            "The wire enum is open (des" + "ign §7.3).",
            "see the Java OCO Des" + "ign §13",
            "as the des" + "ign spec says",
            "the master plan, pl" + "ot.md",
            "an enum is sent as its wire code (ru" + "ling R9)",
            "both ru" + "lings R6 and R9",
            "the Master" + "_Prompt brief",
            "the agent's CLA" + "UDE.md",
            "the .cla" + "ude/ folder",
            "the [notes](../inter" + "nal)");
    for (String line : lines) {
      List<String> problems = new ArrayList<>();
      checkText("x", "1", line, problems, none, true);
      assertThat(problems).as(line).hasSize(1);
    }

    List<String> clean = new ArrayList<>();
    checkText("x", "2", "the design of the stream: one daemon thread", clean, none, true);
    checkText("x", "3", "sdk-behaviour.md §7.3 and the Python plot", clean, none, true);
    checkText("x", "4", "collectInternalTypes(raw, internalTypes);", clean, none, true);
    checkText("x", "5", "the internal state machine", clean, none, true);
    assertThat(clean).isEmpty();
  }

  /** Each label of the build plan fires on its own; code and ordinary prose do not. */
  @Test
  void theScanCatchesEachLabelOfTheBuildPlan() {
    Set<String> none = Set.of();
    List<String> lines =
        List.of(
            "<!-- The read-only live suite (Ta" + "sk 19) -->",
            "the client methods of Ta" + "sk 10's constructor",
            "kept from the end of pha" + "se 1",
            "the Pha" + "se 2 amendment",
            "a pha" + "se 1b item",
            "// ---- fi" + "x round 1",
            "see Rev" + "iew Focus 4");
    for (String line : lines) {
      List<String> problems = new ArrayList<>();
      checkText("x", "1", line, problems, none, true);
      assertThat(problems).as(line).hasSize(1);
    }

    List<String> clean = new ArrayList<>();
    checkText("x", "2", "  void theFixRoundTripKeepsTheBytes() {", clean, none, true);
    checkText("x", "3", "  void aPhase2RowIsKept() {", clean, none, true);
    checkText("x", "4", "a pool task 2 seconds later; a connect-phase failure", clean, none, true);
    checkText("x", "5", "<phase>verify</phase>, the two phases of a call", clean, none, true);
    checkText("x", "6", "Future.cancel(true) on a task interrupts it", clean, none, true);
    assertThat(clean).isEmpty();

    // A wrapped comment cuts a label in two; the joined text still shows it.
    assertThat(
            planLabelAcrossLines(" * the callback server (Rev" + "iew\n * Focus 4: a busy port)"))
        .isTrue();
    assertThat(planLabelAcrossLines("    // kept from Ta" + "sk\n    // 19's suite")).isTrue();
    assertThat(planLabelAcrossLines("the steps of the task\n1. **Host**: list the files"))
        .isFalse();
    assertThat(planLabelAcrossLines(" * a connect-phase\n * failure proves nothing")).isFalse();
  }

  /**
   * Whether {@code tail} (the text after a sandbox URL and its optional {@code /}) is an allowed
   * ending: any run of marks ({@code . , ; : ! ) ] '}, {@code "} and {@code \\"}) followed by a
   * stop (the end of the text, ASCII white space, a backtick, {@code <} or {@code >}).
   */
  static boolean endsTheUrl(String tail) {
    int i = 0;
    while (i < tail.length()) {
      char c = tail.charAt(i);
      if (URL_MARKS.indexOf(c) >= 0 || c == '"') {
        i++;
      } else if (c == '\\' && i + 1 < tail.length() && tail.charAt(i + 1) == '"') {
        i += 2;
      } else {
        return " \t\r\n\f\u000B`<>".indexOf(c) >= 0;
      }
    }
    return true;
  }

  /** Whether {@code text} names the private host anywhere but inside one of the sandbox URLs. */
  static boolean namesPrivateHost(String text) {
    Matcher match = SANDBOX_URL.matcher(text);
    StringBuilder rest = new StringBuilder();
    int last = 0;
    while (match.find()) {
      if (endsTheUrl(text.substring(match.end()))) {
        rest.append(text, last, match.start()).append(' ');
        last = match.end();
      }
    }
    rest.append(text, last, text.length());
    return PRIVATE_HOST.matcher(rest).find();
  }

  private static void checkText(
      String rel,
      String where,
      String text,
      List<String> problems,
      Set<String> verified,
      boolean secrets) {
    Matcher broker = BROKER.matcher(text);
    if (broker.find()) {
      problems.add(rel + " " + where + ": names another broker");
    }
    for (String path : PRIVATE_PATHS) {
      if (text.contains(path)) {
        problems.add(rel + " " + where + ": names a private path");
      }
    }
    if (namesPrivateHost(text)) {
      problems.add(rel + " " + where + ": names a non-production host");
    }
    if (PROCESS_ID.matcher(text).find()) {
      problems.add(rel + " " + where + ": names an internal process id");
    }
    if (PRIVATE_DOC.matcher(text).find()) {
      problems.add(rel + " " + where + ": points into private material");
    }
    if (PLAN_WORDING.matcher(text).find()) {
      problems.add(rel + " " + where + ": uses a label of the build plan (say it in plain prose)");
    }
    if (secrets) {
      String kind = secretShape(rel, text, verified);
      if (kind != null) {
        problems.add(rel + " " + where + ": " + kind); // the value itself is never shown
      }
    }
  }

  private static @Nullable String secretShape(String rel, String line, Set<String> verified) {
    if (PRIVATE_KEY.matcher(line).find()) {
      return "private key";
    }
    if (JWT.matcher(line).find()) {
      return "JWT";
    }
    boolean publicHash =
        (rel.equals(".mvn/wrapper/maven-wrapper.properties") && WRAPPER_SUM.matcher(line).find())
            || (rel.equals("Dockerfile") && DOCKER_FROM_DIGEST.matcher(line).matches());
    Matcher hex = HEX_RUN.matcher(line);
    while (hex.find()) {
      if (!publicHash && secret(hex.group(), verified)) {
        return "long hex token";
      }
    }
    Matcher b64 = B64_RUN.matcher(line);
    while (b64.find()) {
      String run = b64.group().replaceAll("=+$", "");
      if (secret(run, verified) && mixedCaseAndDigits(run) && !codeOrPath(line, b64, run)) {
        return "long base64 token";
      }
    }
    int minimum = KEYWORD.matcher(line).find() ? 20 : WEAK_KEYWORD.matcher(line).find() ? 32 : 0;
    if (minimum > 0) {
      Matcher run = KEYED_RUN.matcher(line);
      while (run.find()) {
        String value = run.group();
        if (value.length() >= minimum
            && secret(value, verified)
            && lettersAndDigits(value)
            && !codeOrPath(line, run, value)) {
          return "token or key value";
        }
      }
    }
    return null;
  }

  /**
   * Java's long camelCase test names ({@code aReadIsRetriedOnA503AndAStateChangingRequestIsNot(})
   * and slash-separated paths of short segments (a Maven repository path) are base64-shaped but are
   * code, not secrets. A random token of 40+ characters is almost never cut into segments of fewer
   * than 20 by its {@code /} characters.
   */
  private static boolean codeOrPath(String line, Matcher match, String run) {
    boolean identifier =
        run.matches("[A-Za-z_][A-Za-z0-9_]*")
            && match.end() < line.length()
            && line.charAt(match.end()) == '(';
    if (identifier) {
      return true;
    }
    if (!run.contains("/")) {
      return false;
    }
    for (String segment : run.split("/")) {
      if (segment.length() >= 20) {
        return false;
      }
    }
    return true;
  }

  private static boolean secret(String run, Set<String> verified) {
    return !verified.contains(run.toLowerCase(java.util.Locale.ROOT)) && !textHex(run);
  }

  /** Hex of UTF-8 text (an encoded request body) decodes; random bytes almost never do. */
  private static boolean textHex(String run) {
    if (run.length() % 2 != 0 || !run.matches("[0-9A-Fa-f]+")) {
      return false;
    }
    return utf8(HexFormat.of().parseHex(run)) != null;
  }

  private static boolean mixedCaseAndDigits(String run) {
    return run.matches(".*[a-z].*") && run.matches(".*[A-Z].*") && run.matches(".*\\d.*");
  }

  private static boolean lettersAndDigits(String run) {
    return run.matches(".*\\d.*") && run.matches(".*[A-Za-z].*");
  }

  private static @Nullable String utf8(byte[] bytes) {
    try {
      String text =
          StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(bytes))
              .toString();
      return text.indexOf('\0') >= 0 ? null : text;
    } catch (CharacterCodingException e) {
      return null;
    }
  }

  /** The SHA-256 values of the shared checksum vectors that recompute from their input. */
  private static Set<String> verifiedChecksums() throws NoSuchAlgorithmException {
    Set<String> verified = new HashSet<>();
    for (VectorFiles.VectorCase c : VectorFiles.load("checksum.json").cases()) {
      if (!(c.input() instanceof Map<?, ?> in) || !(c.expected() instanceof Map<?, ?> out)) {
        continue;
      }
      String joined =
          String.valueOf(in.get("app_key"))
              + String.valueOf(in.get("secret_key"))
              + String.valueOf(in.get("code"));
      String expected = String.valueOf(out.get("checksum")).toLowerCase(java.util.Locale.ROOT);
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(joined.getBytes(StandardCharsets.UTF_8));
      if (HexFormat.of().formatHex(digest).equals(expected)) {
        verified.add(expected);
      }
    }
    return verified;
  }

  /** Every regular file under the module, the skipped directories pruned (never entered). */
  private static List<Path> files() throws IOException {
    List<Path> out = new ArrayList<>();
    Files.walkFileTree(
        Path.of("."),
        new SimpleFileVisitor<>() {
          @Override
          public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
            Path name = dir.getFileName();
            return name != null && SKIPPED_DIRS.contains(name.toString())
                ? FileVisitResult.SKIP_SUBTREE
                : FileVisitResult.CONTINUE;
          }

          @Override
          public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
            if (attrs.isRegularFile()) {
              out.add(file);
            }
            return FileVisitResult.CONTINUE;
          }
        });
    out.sort(null);
    return out;
  }
}
