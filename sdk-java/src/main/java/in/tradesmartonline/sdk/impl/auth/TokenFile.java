package in.tradesmartonline.sdk.impl.auth;

import in.tradesmartonline.sdk.ApiEnvironment;
import in.tradesmartonline.sdk.Secret;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.impl.json.JsonParseException;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.impl.json.JsonWriter;
import in.tradesmartonline.sdk.impl.log.SdkLog;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The per-user token file shared with the Python and JavaScript SDKs (sdk-behaviour.md §6.5, §13),
 * so a login made with any SDK's login command serves all of them.
 *
 * <p>Location: {@code TRADESMART_TOKEN_FILE}, else {@code %APPDATA%\tradesmart\token.json} on
 * Windows and {@code $XDG_CONFIG_HOME/tradesmart/token.json} elsewhere. The home folder comes from
 * the injected environment ({@code USERPROFILE} on Windows, {@code HOME} elsewhere), never from the
 * JVM's {@code user.home}.
 *
 * <p>Content: a JSON object with {@code client_id}, {@code access_token}, {@code issued_at} and
 * {@code expires_at}. Written atomically (folder {@code rwx------}, a temp file created exclusively
 * with {@code rw-------}, forced to disk, then moved over the target). The resolved default folder
 * (the default location's {@code tradesmart} folder), when it exists and this user owns it, loses
 * its group and other bits; any other folder open to group or others (another folder named {@code
 * tradesmart} included) is left unchanged with a WARN. On a store with ACLs instead (Windows, NTFS)
 * the file gets full control for this process's user and its owner only, and no inherited entries
 * (docs/security.md). On a file system with POSIX attributes, reading refuses a file owned by
 * another user or open to group/others.
 *
 * <p>Writing logs one INFO when it restricts the SDK's folder and one WARN when it cannot restrict
 * the folder or the file (logger {@code tradesmart}), naming the last path segment only. Messages
 * name the file, never its contents.
 */
public final class TokenFile {

  /** The variable that overrides the location. */
  public static final String ENV_VAR = "TRADESMART_TOKEN_FILE";

  private static final SdkLog LOG = SdkLog.of("tradesmart");

  private static final String DIR_NAME = "tradesmart";
  private static final String FILE_NAME = "token.json";
  private static final String SANDBOX_FILE_NAME = "sandbox-token.json";

  /** How far {@code issued_at} may lie ahead of this computer's clock. */
  private static final Duration ISSUE_SKEW = Duration.ofMinutes(5);

  /**
   * The only accepted timestamp form: {@code YYYY-MM-DDTHH:MM:SS}, optionally 1 to 9 fraction
   * digits, then {@code Z}, {@code z} or {@code ±HH:MM}.
   */
  private static final Pattern TIMESTAMP =
      Pattern.compile(
          "([0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2})"
              + "(?:\\.([0-9]{1,9}))?([Zz]|[+-][0-9]{2}:[0-9]{2})");

  /** Seconds precision and a numeric offset with a colon (never {@code Z}). */
  private static final DateTimeFormatter WRITE_FORMAT =
      DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ssxxx");

  private static final Set<PosixFilePermission> FILE_MODE =
      PosixFilePermissions.fromString("rw-------");
  private static final Set<PosixFilePermission> DIR_MODE =
      PosixFilePermissions.fromString("rwx------");
  private static final Set<PosixFilePermission> GROUP_OR_OTHERS =
      EnumSet.of(
          PosixFilePermission.GROUP_READ,
          PosixFilePermission.GROUP_WRITE,
          PosixFilePermission.GROUP_EXECUTE,
          PosixFilePermission.OTHERS_READ,
          PosixFilePermission.OTHERS_WRITE,
          PosixFilePermission.OTHERS_EXECUTE);

  /** The mode bits of group and others ({@code rwx} each), nothing else. */
  private static final int GROUP_OTHER_BITS = 077;

  /** The most bytes the environment judge of the save and logout refusals reads (1 MiB). */
  static final int JUDGE_LIMIT = 1 << 20;

  /** The most folders remembered for the once-per-JVM open-folder WARN. */
  private static final int FOLDER_WARNED_MAX = 64;

  /** The folders (as URIs) whose open-folder WARN was given in this JVM. */
  private static final Set<String> FOLDER_WARNED = ConcurrentHashMap.newKeySet();

  private static final SecureRandom RANDOM = new SecureRandom();

  private TokenFile() {}

  // ---- location ------------------------------------------------------------------------------

  /**
   * Where the token file lives. {@code TRADESMART_TOKEN_FILE} is stripped (blank counts as unset),
   * a leading {@code ~} is expanded to the home folder, and a relative path is made absolute
   * against {@code cwd}; a symbolic link is not resolved (its own path is used). Otherwise {@code
   * %APPDATA%\tradesmart\token.json} on Windows (fallback {@code ~\AppData\Roaming}) and {@code
   * $XDG_CONFIG_HOME/tradesmart/token.json} elsewhere (fallback {@code ~/.config}).
   *
   * @param env the environment to read (never the JVM's system properties)
   * @param platform whose rules apply
   * @param cwd the current folder, for relative paths
   * @return the absolute path
   * @throws ConfigurationException when the home folder is needed and its variable is not set, or
   *     when a variable holds a path the file system rejects (the message never repeats the value)
   */
  public static Path resolvePath(
      Function<String, @Nullable String> env, Platform platform, Path cwd) {
    return resolvePath(env, platform, cwd, ApiEnvironment.PRODUCTION);
  }

  /**
   * As {@link #resolvePath(Function, Platform, Path)} for {@code environment}: the sandbox reads
   * {@code TRADESMART_SANDBOX_TOKEN_FILE} (never the production variable) and its default is {@code
   * sandbox-token.json} in the production default's folder (§6.8).
   *
   * @param env the environment to read
   * @param platform whose rules apply
   * @param cwd the current folder, for relative paths
   * @param environment the environment whose file is wanted
   * @return the absolute path
   * @throws ConfigurationException as {@link #resolvePath(Function, Platform, Path)}
   */
  public static Path resolvePath(
      Function<String, @Nullable String> env,
      Platform platform,
      Path cwd,
      ApiEnvironment environment) {
    try {
      return resolvePathText(env, platform, cwd, environment);
    } catch (InvalidPathException e) {
      // A folder variable (APPDATA, XDG_CONFIG_HOME, the home folder) is named by path() below,
      // so only TRADESMART_TOKEN_FILE's own text is left. For example cmd.exe's
      // `set TRADESMART_TOKEN_FILE="C:\...\tok.json"` keeps the quotes.
      throw new ConfigurationException(
          Environments.variables(environment).tokenFile()
              + " is not a valid path; set it to the token file's path without quotes");
    }
  }

  /**
   * The per-user default token file of {@code environment}, whatever its token-file variable says:
   * {@code token.json} or {@code sandbox-token.json} in the per-user folder.
   *
   * @param env the environment to read (the token-file variable of {@code environment} is ignored)
   * @param platform whose rules apply
   * @param cwd the current folder
   * @param environment the environment whose default file is wanted
   * @return the absolute path
   * @throws ConfigurationException when the home folder is needed and unknown, or a folder variable
   *     is not a path
   */
  public static Path defaultPath(
      Function<String, @Nullable String> env,
      Platform platform,
      Path cwd,
      ApiEnvironment environment) {
    String variable = Environments.variables(environment).tokenFile();
    return resolvePath(
        name -> variable.equals(name) ? null : env.apply(name), platform, cwd, environment);
  }

  private static Path resolvePathText(
      Function<String, @Nullable String> env,
      Platform platform,
      Path cwd,
      ApiEnvironment environment) {
    Path base = cwd.toAbsolutePath();
    FileSystem fs = base.getFileSystem();
    String variable = Environments.variables(environment).tokenFile();
    String override = value(env, variable);
    if (override != null) {
      String text = localSeparators(override, platform, fs);
      Path path;
      if (text.equals("~")) {
        path = home(env, platform, fs, variable);
      } else if (text.startsWith("~/") || text.startsWith("~" + fs.getSeparator())) {
        path = home(env, platform, fs, variable).resolve(text.substring(2));
      } else {
        path = fs.getPath(text);
      }
      return base.resolve(path).normalize();
    }
    Path folder;
    if (platform == Platform.WINDOWS) {
      String appdata = value(env, "APPDATA");
      folder =
          appdata != null
              ? path(fs, localSeparators(appdata, platform, fs), "APPDATA", variable)
              : home(env, platform, fs, variable).resolve("AppData").resolve("Roaming");
    } else {
      String xdg = value(env, "XDG_CONFIG_HOME");
      folder =
          xdg != null
              ? path(fs, xdg, "XDG_CONFIG_HOME", variable)
              : home(env, platform, fs, variable).resolve(".config");
    }
    String name = environment == ApiEnvironment.SANDBOX ? SANDBOX_FILE_NAME : FILE_NAME;
    return base.resolve(folder.resolve(DIR_NAME).resolve(name)).normalize();
  }

  /**
   * A Windows path with the file system's own separator, so the Windows rules also run (in tests)
   * on a file system whose separator is {@code /}. A no-op on Windows itself.
   */
  private static String localSeparators(String text, Platform platform, FileSystem fs) {
    String separator = fs.getSeparator();
    return platform == Platform.WINDOWS && !separator.equals("\\")
        ? text.replace("\\", separator)
        : text;
  }

  /**
   * The home folder from the environment: {@code USERPROFILE} on Windows, {@code HOME} else; the
   * messages name the environment's token-file {@code variable} (§6.8).
   */
  private static Path home(
      Function<String, @Nullable String> env, Platform platform, FileSystem fs, String variable) {
    if (platform == Platform.WINDOWS) {
      String profile = value(env, "USERPROFILE");
      if (profile != null) {
        return path(fs, localSeparators(profile, platform, fs), "USERPROFILE", variable);
      }
      String drive = value(env, "HOMEDRIVE");
      String homePath = value(env, "HOMEPATH");
      if (drive != null && homePath != null) {
        return path(
            fs,
            localSeparators(drive + homePath, platform, fs),
            "HOMEDRIVE and HOMEPATH",
            variable);
      }
      throw new ConfigurationException(
          "cannot find the home folder: USERPROFILE is not set; set it, or set "
              + variable
              + " to the token file's path");
    }
    String home = value(env, "HOME");
    if (home == null) {
      throw new ConfigurationException(
          "cannot find the home folder: HOME is not set; set it, or set "
              + variable
              + " to the token file's path");
    }
    return path(fs, home, "HOME", variable);
  }

  /**
   * {@code text}, read from {@code from}, as a path; a value the file system rejects is a {@code
   * ConfigurationException} naming that variable (also when it only expands the {@code ~} of the
   * token-file variable) and the environment's token-file {@code variable}, never repeating the
   * value.
   */
  private static Path path(FileSystem fs, String text, String from, String variable) {
    try {
      return fs.getPath(text);
    } catch (InvalidPathException e) {
      String verb = from.contains(" and ") ? " are" : " is";
      throw new ConfigurationException(
          from
              + verb
              + " not a valid path; fix it, or set "
              + variable
              + " to the token file's full path");
    }
  }

  /** An environment value without surrounding whitespace; {@code null} when unset or blank. */
  static @Nullable String value(Function<String, @Nullable String> env, String name) {
    String text = env.apply(name);
    if (text == null) {
      return null;
    }
    String stripped = Whitespace.strip(text);
    return stripped.isEmpty() ? null : stripped;
  }

  // ---- read ----------------------------------------------------------------------------------

  /**
   * Reads the saved login at {@code path}.
   *
   * <p>Every field must be a non-blank string (trimmed); the timestamps must match the accepted
   * form exactly. An {@code issued_at} more than 5 minutes after {@code clock}'s time refuses the
   * file, and {@code expires_at} is capped at the first 06:00 IST after {@code issued_at}, so an
   * edited file cannot extend the token's validity. The token itself is not checked here (the
   * client checks it when it is set).
   *
   * @param path the token file
   * @param clock this computer's clock
   * @return the login, or empty when there is no file
   * @throws ConfigurationException when the file exists but cannot be used; the message names the
   *     file and the problem, never its contents
   */
  public static Optional<StoredLogin> read(Path path, Clock clock) {
    return read(path, clock, ApiEnvironment.PRODUCTION);
  }

  /**
   * As {@link #read(Path, Clock)} for a client of {@code environment}: the file's environment is
   * judged first (§6.8), so a login of the other environment is refused with the command that logs
   * in to this one.
   *
   * @param path the token file
   * @param clock this computer's clock
   * @param environment the environment of the client reading it
   * @return the login, or empty when there is no file
   * @throws ConfigurationException when the file exists but cannot be used, or holds the other
   *     environment's login
   */
  public static Optional<StoredLogin> read(Path path, Clock clock, ApiEnvironment environment) {
    String text = readPrivateText(path, "saved login", ConfigurationException::new);
    if (text == null) {
      return Optional.empty();
    }
    Object data;
    try {
      data = JsonReader.parse(text);
    } catch (JsonParseException e) {
      throw refuse(path, "is not valid JSON");
    }
    if (!(data instanceof Map<?, ?> map)) {
      throw refuse(path, "is not a JSON object");
    }
    ApiEnvironment savedIn = environmentOf(map);
    if (savedIn == null) {
      throw refuse(path, "has an invalid 'environment'");
    }
    if (savedIn != environment) {
      throw new OtherEnvironmentLoginException(
          "the saved login at "
              + path
              + " is for "
              + Environments.describe(savedIn)
              + "; log in with: "
              + Environments.loginCommand(environment));
    }
    OffsetDateTime issuedAt = timestamp(map, "issued_at", path);
    if (issuedAt.toInstant().isAfter(clock.instant().plus(ISSUE_SKEW))) {
      // Otherwise the 06:00 IST cap below, anchored on issued_at, would not bound anything.
      throw refuse(
          path, "has an 'issued_at' in the future (check this computer's clock); log in again");
    }
    OffsetDateTime stored = timestamp(map, "expires_at", path);
    OffsetDateTime cap = Expiry.next(issuedAt);
    OffsetDateTime expiresAt = stored.toInstant().isBefore(cap.toInstant()) ? stored : cap;
    String token = field(map, "access_token", path);
    String clientId = field(map, "client_id", path);
    return Optional.of(new StoredLogin(clientId, Secret.of(token), issuedAt, expiresAt));
  }

  /**
   * The token file holds the other environment's login; the message already names the login command
   * of the reader's environment, so a caller adds no second login hint (§6.8).
   */
  public static final class OtherEnvironmentLoginException extends ConfigurationException {
    private static final long serialVersionUID = 1L;

    OtherEnvironmentLoginException(String message) {
      super(message);
    }
  }

  private static ConfigurationException refuse(Path path, String problem) {
    return new ConfigurationException("the saved login at " + path + " " + problem);
  }

  /** The non-blank string {@code key}, trimmed. */
  private static String field(Map<?, ?> map, String key, Path path) {
    if (map.get(key) instanceof String s && !Whitespace.isBlank(s)) {
      return Whitespace.strip(s);
    }
    throw refuse(path, "has no usable '" + key + "'");
  }

  private static OffsetDateTime timestamp(Map<?, ?> map, String key, Path path) {
    OffsetDateTime value = parseTimestamp(field(map, key, path));
    if (value == null) {
      throw refuse(path, "has an invalid '" + key + "'");
    }
    return value;
  }

  /**
   * A token-file timestamp, or {@code null} when the text is not in the accepted form or is not a
   * real date and time. Fractions beyond microseconds are truncated.
   */
  static @Nullable OffsetDateTime parseTimestamp(String text) {
    Matcher m = TIMESTAMP.matcher(text);
    if (!m.matches()) {
      return null;
    }
    String fraction = m.group(2);
    String zone = m.group(3);
    try {
      LocalDateTime local = LocalDateTime.parse(m.group(1));
      if (local.getYear() < 1) {
        return null;
      }
      if (fraction != null) {
        String micros = (fraction.length() > 6 ? fraction.substring(0, 6) : fraction);
        int nanos = Integer.parseInt((micros + "000000").substring(0, 6)) * 1000;
        local = local.withNano(nanos);
      }
      ZoneOffset offset = zone.equalsIgnoreCase("z") ? ZoneOffset.UTC : ZoneOffset.of(zone);
      return OffsetDateTime.of(local, offset);
    } catch (DateTimeException e) {
      return null;
    }
  }

  /**
   * The UTF-8 text of the file, or {@code null} when there is none. On a file system with POSIX
   * attributes the owner and mode are checked before the text is read.
   *
   * <p>Java cannot read the attributes of an open channel (there is no {@code fstat}), so the check
   * is not bound to the opened handle; it only narrows the window. The attributes are read by path
   * before opening and again after opening, and the file's identity ({@code fileKey()}: device and
   * inode) must be the same both times, so a file swapped in between is refused. When the file
   * system gives no identity ({@code fileKey()} is {@code null}) the two reads cannot be shown to
   * be the same file, and the file is refused ("cannot be read"): the safer reading.
   *
   * <p>Shared with the saved-keys file ({@link KeyFile}).
   *
   * @param path the file
   * @param what names the file in a message ({@code "saved login"}, {@code "saved keys"}): {@code
   *     the <what> at <path> <problem>}
   * @param fail makes the exception thrown for a message
   */
  static @Nullable String readPrivateText(
      Path path, String what, Function<String, ? extends ConfigurationException> fail) {
    Function<String, ConfigurationException> refuse =
        problem -> fail.apply("the " + what + " at " + path + " " + problem);
    BasicFileAttributes before;
    try {
      before = Files.readAttributes(path, BasicFileAttributes.class);
    } catch (NoSuchFileException e) {
      return null;
    } catch (IOException | RuntimeException e) {
      throw refuse.apply("cannot be read");
    }
    if (!before.isRegularFile()) {
      throw refuse.apply("cannot be read");
    }
    byte[] bytes;
    try (SeekableByteChannel channel = Files.newByteChannel(path, StandardOpenOption.READ)) {
      PosixFileAttributeView view = Files.getFileAttributeView(path, PosixFileAttributeView.class);
      if (view != null) {
        PosixFileAttributes attributes = view.readAttributes();
        Object identity = before.fileKey();
        if (identity == null || !identity.equals(attributes.fileKey())) {
          throw refuse.apply("cannot be read");
        }
        String problem = privacyProblem(path, attributes);
        if (problem != null) {
          throw refuse.apply(problem);
        }
      }
      try (InputStream in = Channels.newInputStream(channel)) {
        bytes = in.readAllBytes();
      }
    } catch (NoSuchFileException e) {
      return null;
    } catch (IOException | SecurityException e) {
      throw refuse.apply("cannot be read");
    }
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes))
          .toString();
    } catch (CharacterCodingException e) {
      throw refuse.apply("cannot be read");
    }
  }

  /**
   * Why a file owned by someone else or open to group/others is refused (like ssh); {@code null}
   * when it is private. When this process's user cannot be looked up (a user id without a name),
   * only the mode is checked.
   */
  private static @Nullable String privacyProblem(Path path, PosixFileAttributes attributes) {
    UserPrincipal me = currentUser(path.getFileSystem());
    if (me != null && !me.equals(attributes.owner())) {
      return "is owned by another user; delete it and log in again";
    }
    for (PosixFilePermission permission : attributes.permissions()) {
      if (GROUP_OR_OTHERS.contains(permission)) {
        return "has unsafe permissions (group or others can access it); delete it and log in"
            + " again, or restrict it with chmod 600";
      }
    }
    return null;
  }

  private static @Nullable UserPrincipal currentUser(FileSystem fs) {
    String name = System.getProperty("user.name");
    if (name == null || name.isEmpty()) {
      return null;
    }
    try {
      return fs.getUserPrincipalLookupService().lookupPrincipalByName(name);
    } catch (IOException | UnsupportedOperationException e) {
      return null;
    }
  }

  // ---- the file's environment (§6.8) ----------------------------------------------------

  /**
   * The environment a parsed login file holds: its {@code environment} field (absent is
   * production), trimmed, ASCII case ignored (a look-alike such as U+017F is refused).
   *
   * @return the environment, or {@code null} for a value that is not one of the two words
   */
  static @Nullable ApiEnvironment environmentOf(Map<?, ?> data) {
    if (!data.containsKey("environment")) {
      return ApiEnvironment.PRODUCTION;
    }
    if (!(data.get("environment") instanceof String value)) {
      return null;
    }
    String text = Whitespace.strip(value);
    if (!text.chars().allMatch(c -> c < 0x80)) {
      return null;
    }
    return ApiEnvironment.ofWire(text.toLowerCase(java.util.Locale.ROOT));
  }

  /**
   * The environment of the login in {@code path}, judged on its {@code environment} field only.
   *
   * <p>A path that is not a regular file (a FIFO, a device, a folder) is never opened, so the judge
   * never waits on a FIFO, and at most 1 MiB is read. The permissions are not checked: a loose-mode
   * file still names its environment.
   *
   * @return {@code null} when there is no file or its environment cannot be read (unreadable, not a
   *     regular file, too large, not JSON, not an object, an unknown value)
   */
  public static @Nullable ApiEnvironment fileEnvironment(Path path) {
    try {
      BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
      if (!attributes.isRegularFile() || attributes.size() > JUDGE_LIMIT) {
        return null;
      }
      byte[] bytes;
      try (InputStream in = Files.newInputStream(path)) {
        bytes = in.readNBytes(JUDGE_LIMIT + 1);
      }
      if (bytes.length > JUDGE_LIMIT) {
        return null;
      }
      String text =
          StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(bytes))
              .toString();
      Object data = JsonReader.parse(text);
      return data instanceof Map<?, ?> map ? environmentOf(map) : null;
    } catch (IOException | RuntimeException e) {
      return null;
    }
  }

  /**
   * Why a login of {@code environment} must not be saved over {@code path}.
   *
   * @param path the token file
   * @param environment the environment of the login to save
   * @param pathArg {@code path} as one command-line argument (the removal command the refusal
   *     names), with the PowerShell mark when its quoting works only there
   * @param variableSet whether {@code TRADESMART_ENVIRONMENT} is set (not blank)
   * @return the message, or {@code null} when it may (no file, the same environment, or an
   *     unreadable environment)
   */
  public static @Nullable String refuseSave(
      Path path, ApiEnvironment environment, String pathArg, boolean variableSet) {
    ApiEnvironment found = fileEnvironment(path);
    return found == null || found == environment
        ? null
        : Environments.saveRefusal(path, found, pathArg, variableSet);
  }

  /**
   * Why {@code logout} of {@code environment} must not remove {@code path}.
   *
   * @param path the token file
   * @param environment the environment of the logout
   * @param pathArg {@code path} as one command-line argument
   * @param variableSet whether {@code TRADESMART_ENVIRONMENT} is set (not blank)
   * @return the message, or {@code null} when it may
   */
  public static @Nullable String refuseLogout(
      Path path, ApiEnvironment environment, String pathArg, boolean variableSet) {
    ApiEnvironment found = fileEnvironment(path);
    return found == null || found == environment
        ? null
        : Environments.logoutRefusal(path, found, pathArg, variableSet);
  }

  // ---- write ---------------------------------------------------------------------------------

  /**
   * The text of a timestamp as written: {@code YYYY-MM-DDTHH:MM:SS±HH:MM} at the value's own
   * offset, seconds precision (the fraction is dropped), never {@code Z}.
   *
   * @param value the instant and offset to write
   * @return the text
   */
  public static String formatTimestamp(OffsetDateTime value) {
    return value.truncatedTo(ChronoUnit.SECONDS).format(WRITE_FORMAT);
  }

  /**
   * Writes the login to {@code path} atomically: the folder is created {@code rwx------} when it
   * does not exist (the resolved default folder, when it exists, is restricted to its owner), a
   * temp file {@code .<name>.<random>.tmp} is created exclusively with {@code rw-------} (an
   * owner-only ACL on Windows), written, forced to disk and moved over {@code path}. No partial
   * file is left on failure.
   *
   * @param path the token file
   * @param login the login to save
   * @throws IOException when the folder or file cannot be written
   */
  public static void write(Path path, StoredLogin login) throws IOException {
    write(path, login, ApiEnvironment.PRODUCTION);
  }

  /**
   * As {@link #write(Path, StoredLogin)} for a login of {@code environment}: a sandbox login also
   * stores {@code "environment": "sandbox"} as its last field; a production login keeps the
   * original form, with no {@code environment} field (§6.8).
   *
   * @param path the token file
   * @param login the login to save
   * @param environment the environment the login is for
   * @throws IOException when the folder or file cannot be written
   */
  public static void write(Path path, StoredLogin login, ApiEnvironment environment)
      throws IOException {
    Map<String, Object> content = new LinkedHashMap<>();
    content.put("client_id", login.clientId());
    content.put("access_token", login.accessToken().reveal());
    content.put("issued_at", formatTimestamp(login.issuedAt()));
    content.put("expires_at", formatTimestamp(login.expiresAt()));
    if (environment == ApiEnvironment.SANDBOX) {
      content.put("environment", environment.wire());
    }
    writePrivate(path, JsonWriter.write(content));
  }

  /**
   * Writes {@code payload} to {@code target} atomically, owner-only (shared with the saved-keys
   * file, credentials.json).
   *
   * @param target the file to replace
   * @param payload its new text (UTF-8)
   * @throws IOException when the folder or file cannot be written
   */
  public static void writePrivate(Path target, String payload) throws IOException {
    writePrivate(target, payload, LOG);
  }

  /**
   * As {@link #writePrivate(Path, String)}, logging to {@code log}: one INFO when the SDK's folder
   * is restricted (POSIX), one WARN when another folder is open to group or others, when a folder's
   * mode cannot be read or changed, when the store has neither POSIX permissions nor ACLs, or when
   * the ACL cannot be set. A message names the last path segment only.
   */
  static void writePrivate(Path target, String payload, SdkLog log) throws IOException {
    writePrivate(
        target, payload, log, UNIX_MODES, defaultFolder(System::getenv, Platform.current()));
  }

  /** Reads and changes a folder's mode bits ({@code st_mode}); a seam for the failure tests. */
  interface FolderModes {
    int mode(Path folder) throws IOException;

    void setMode(Path folder, int mode) throws IOException;

    /** The store (drive) holding {@code folder}. */
    default FileStore store(Path folder) throws IOException {
      return Files.getFileStore(folder);
    }
  }

  /** The {@code unix:mode} attribute (setgid and sticky included). */
  static final FolderModes UNIX_MODES =
      new FolderModes() {
        @Override
        public int mode(Path folder) throws IOException {
          return (Integer) Files.getAttribute(folder, "unix:mode");
        }

        @Override
        public void setMode(Path folder, int mode) throws IOException {
          Files.setAttribute(folder, "unix:mode", mode);
        }
      };

  /**
   * As {@link #writePrivate(Path, String, SdkLog)}, with {@code modes} for the folder and {@code
   * sdkFolder}, the SDK's own default folder ({@link #defaultFolder}; {@code null} when unknown).
   */
  static void writePrivate(
      Path target, String payload, SdkLog log, FolderModes modes, @Nullable Path sdkFolder)
      throws IOException {
    Path absolute = target.toAbsolutePath();
    Path folder = Objects.requireNonNull(absolute.getParent(), "the token file has no folder");
    // The file mode comes from the file system's views, which cannot fail: a drive that cannot be
    // looked up must never cost the file its rw-------.
    boolean posix = folder.getFileSystem().supportedFileAttributeViews().contains("posix");
    boolean created = false;
    if (!Files.isDirectory(folder)) {
      if (posix) {
        Files.createDirectories(folder, PosixFilePermissions.asFileAttribute(DIR_MODE));
        Files.setPosixFilePermissions(folder, DIR_MODE); // whatever the umask
      } else {
        Files.createDirectories(folder);
      }
      created = true;
    }
    // ACLs or the WARN: decided by the folder's own drive (a FAT drive or a share may lack ACLs on
    // Windows), or by the file system's views when the drive cannot be looked up.
    boolean acl = !posix && aclSupported(folder, modes);
    if (posix && !created) {
      checkFolder(folder, log, modes, sdkFolder);
    }
    if (!posix && !acl) {
      log.warn(
          "the file system of '{}' supports neither POSIX permissions nor ACLs: other users of"
              + " this computer may be able to read it",
          absolute.getFileName());
    }
    byte[] random = new byte[8];
    RANDOM.nextBytes(random);
    Path temp =
        folder.resolve(
            "." + absolute.getFileName() + "." + HexFormat.of().formatHex(random) + ".tmp");
    Set<OpenOption> options = Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    FileAttribute<?>[] attributes =
        posix
            ? new FileAttribute<?>[] {PosixFilePermissions.asFileAttribute(FILE_MODE)}
            : new FileAttribute<?>[0];
    // Created exclusively: if this fails, there is nothing of ours to clean up.
    FileChannel channel = FileChannel.open(temp, options, attributes);
    try {
      try (channel) {
        if (posix) {
          Files.setPosixFilePermissions(temp, FILE_MODE); // whatever the umask
        } else if (acl) {
          ownerOnlyAcl(temp, absolute, log); // before anything is written
        }
        ByteBuffer buffer = ByteBuffer.wrap(payload.getBytes(StandardCharsets.UTF_8));
        while (buffer.hasRemaining()) {
          channel.write(buffer);
        }
        channel.force(true);
      }
      Files.move(temp, absolute, StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException | RuntimeException | Error e) {
      try {
        Files.deleteIfExists(temp);
      } catch (IOException cleanup) {
        e.addSuppressed(cleanup);
      }
      throw e;
    }
  }

  /**
   * Whether the drive holding {@code folder} supports ACLs; when the drive cannot be looked up,
   * whether its file system lists the {@code acl} view.
   */
  private static boolean aclSupported(Path folder, FolderModes modes) {
    try {
      return modes.store(folder).supportsFileAttributeView(AclFileAttributeView.class);
    } catch (IOException | RuntimeException e) {
      return folder.getFileSystem().supportedFileAttributeViews().contains("acl");
    }
  }

  /**
   * Whether {@code folder}'s open-folder WARN is still to be given in this JVM (and records it).
   * Past {@value #FOLDER_WARNED_MAX} folders it warns every time rather than grow the set.
   */
  private static boolean firstWarningFor(Path folder) {
    String key = folder.toUri().toString();
    if (FOLDER_WARNED.contains(key)) {
      return false;
    }
    return FOLDER_WARNED.size() >= FOLDER_WARNED_MAX || FOLDER_WARNED.add(key);
  }

  /**
   * The SDK's own folder: the default location's {@code tradesmart} folder, as {@link #resolvePath}
   * gives it when {@code TRADESMART_TOKEN_FILE} is not set (absolute and normalized); {@code null}
   * when it cannot be resolved (no home folder, a variable that is not a path).
   *
   * @param env the environment ({@code TRADESMART_TOKEN_FILE} in it is ignored)
   * @param platform whose rules apply
   */
  static @Nullable Path defaultFolder(Function<String, @Nullable String> env, Platform platform) {
    Function<String, @Nullable String> withoutOverride =
        name -> ENV_VAR.equals(name) ? null : env.apply(name);
    try {
      Path file =
          resolvePathText(
              withoutOverride, platform, Path.of("").toAbsolutePath(), ApiEnvironment.PRODUCTION);
      Path folder = file.getParent();
      return folder == null ? null : folder.normalize();
    } catch (ConfigurationException | InvalidPathException | SecurityException e) {
      return null;
    }
  }

  /**
   * An existing folder open to group or others (docs/security.md):
   *
   * <ul>
   *   <li>the SDK's own folder ({@code sdkFolder}: the default location's {@code tradesmart}
   *       folder, compared as a normalized absolute path), owned by this user: its group and other
   *       {@code rwx} bits are dropped (owner, setgid and sticky bits stay), with one INFO;
   *   <li>any other folder (a home folder, a folder shared with a group on purpose, any other
   *       folder named {@code tradesmart}), the SDK's folder when it is a symbolic link (a mode
   *       change would reach the link's target), or the SDK's folder owned by someone else: left
   *       unchanged, with one WARN per folder per JVM.
   * </ul>
   *
   * <p>A failure to read or change the mode is one WARN, and the save goes on (fail open, as the
   * ACL path). Every message names the folder's last segment only.
   */
  private static void checkFolder(
      Path folder, SdkLog log, FolderModes modes, @Nullable Path sdkFolder) {
    Object name = folder.getFileName();
    try {
      int mode = modes.mode(folder);
      if ((mode & GROUP_OTHER_BITS) == 0) {
        return;
      }
      Path normalized = folder.toAbsolutePath().normalize();
      UserPrincipal me = currentUser(folder.getFileSystem());
      if (sdkFolder == null
          || !normalized.equals(sdkFolder.toAbsolutePath().normalize())
          || Files.isSymbolicLink(folder) // a mode change would follow the link to its target
          || me == null
          || !me.equals(Files.getOwner(folder))) {
        if (firstWarningFor(normalized)) {
          log.warn(
              "group or others can access the folder '{}': other users of this computer may be"
                  + " able to replace the saved files; restrict it with chmod 700",
              name);
        }
        return;
      }
      modes.setMode(folder, mode & 07777 & ~GROUP_OTHER_BITS);
      if ((modes.mode(folder) & GROUP_OTHER_BITS) != 0) {
        log.warn(
            "could not restrict the folder '{}' to its owner: other users of this computer may be"
                + " able to replace the saved files",
            name);
        return;
      }
      log.info("restricted the folder '{}' to its owner: group and others could access it", name);
    } catch (IOException | RuntimeException e) {
      log.warn(
          "could not check the permissions of the folder '{}' ({}): other users of this computer"
              + " may be able to replace the saved files",
          name,
          e.getClass().getSimpleName());
    }
  }

  /**
   * Replaces {@code file}'s ACL with full control for this process's user and, when it differs, for
   * the file's owner (an elevated process can have {@code BUILTIN\Administrators} as owner): no
   * other and no inherited entries (NTFS). When the ACL cannot be set, one WARN naming {@code
   * target}'s last segment, and the write goes on (as on a file system without ACLs).
   */
  private static void ownerOnlyAcl(Path file, Path target, SdkLog log) {
    try {
      AclFileAttributeView view = Files.getFileAttributeView(file, AclFileAttributeView.class);
      if (view == null) {
        throw new IOException("no ACL view");
      }
      UserPrincipal user = currentUser(file.getFileSystem());
      if (user == null) {
        throw new IOException("this process's user cannot be looked up");
      }
      UserPrincipal owner = view.getOwner();
      List<AclEntry> acl = new ArrayList<>();
      acl.add(fullControl(user));
      if (!user.equals(owner)) {
        acl.add(fullControl(owner));
      }
      view.setAcl(acl);
    } catch (IOException | RuntimeException e) {
      log.warn(
          "could not restrict '{}' to its owner ({}): other users of this computer may be able to"
              + " read it",
          target.getFileName(),
          e.getClass().getSimpleName());
    }
  }

  private static AclEntry fullControl(UserPrincipal principal) {
    return AclEntry.newBuilder()
        .setType(AclEntryType.ALLOW)
        .setPrincipal(principal)
        .setPermissions(EnumSet.allOf(AclEntryPermission.class))
        .build();
  }
}
