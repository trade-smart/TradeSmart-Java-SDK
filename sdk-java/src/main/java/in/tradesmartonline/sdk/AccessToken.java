package in.tradesmartonline.sdk;

import in.tradesmartonline.sdk.errors.ResponseParseException;
import in.tradesmartonline.sdk.impl.auth.Expiry;
import in.tradesmartonline.sdk.impl.json.JsonWriter;
import in.tradesmartonline.sdk.impl.log.Redactor;
import in.tradesmartonline.sdk.impl.types.FieldParseException;
import in.tradesmartonline.sdk.impl.types.FieldTypes;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;

/**
 * The result of {@code GenAcsTok}: an access token and when it expires (sdk-behaviour.md §6.3,
 * {@code models.md} "AccessToken"). Immutable.
 *
 * <p>The token values are {@link Secret}s, masked in {@link #toString()} and in {@link #raw()}.
 * {@link #expiresAt()} is the first 06:00 IST strictly after {@link #issuedAt()}; the server's
 * {@code expires_in} is kept but not used.
 *
 * @since 2.1.0
 */
public final class AccessToken {

  private static final String ENDPOINT = "GenAcsTok";

  /** The wire keys this model names; every other key is in {@link #extra()}. */
  private static final List<String> NAMED =
      List.of("access_token", "susertoken", "refresh_token", "expires_in", "uid", "actid", "uname");

  private final Secret accessToken;
  private final @Nullable Secret susertoken;
  private final @Nullable Secret refreshToken;
  private final @Nullable String expiresIn;
  private final @Nullable String userId;
  private final @Nullable String accountId;
  private final @Nullable String uname;
  private final OffsetDateTime issuedAt;
  private final OffsetDateTime expiresAt;
  private final Map<String, @Nullable Object> raw;
  private final Map<String, @Nullable Object> extra;

  private AccessToken(
      Secret accessToken,
      @Nullable Secret susertoken,
      @Nullable Secret refreshToken,
      @Nullable String expiresIn,
      @Nullable String userId,
      @Nullable String accountId,
      @Nullable String uname,
      OffsetDateTime issuedAt,
      OffsetDateTime expiresAt,
      Map<String, @Nullable Object> raw) {
    this.accessToken = accessToken;
    this.susertoken = susertoken;
    this.refreshToken = refreshToken;
    this.expiresIn = expiresIn;
    this.userId = userId;
    this.accountId = accountId;
    this.uname = uname;
    this.issuedAt = Objects.requireNonNull(issuedAt, "issuedAt");
    this.expiresAt = Objects.requireNonNull(expiresAt, "expiresAt");
    this.raw = raw;
    Map<String, @Nullable Object> rest = new LinkedHashMap<>(raw);
    rest.keySet().removeAll(NAMED);
    this.extra = Collections.unmodifiableMap(rest);
  }

  /**
   * A token issued at {@code issuedAt}; it expires at the first 06:00 IST strictly after it.
   *
   * @param token the access token
   * @param issuedAt when it was issued
   * @return the token
   */
  public static AccessToken of(String token, OffsetDateTime issuedAt) {
    return of(token, issuedAt, Expiry.next(issuedAt));
  }

  /**
   * A token with explicit times (for example a saved login).
   *
   * @param token the access token
   * @param issuedAt when it was issued
   * @param expiresAt when it expires
   * @return the token
   */
  public static AccessToken of(String token, OffsetDateTime issuedAt, OffsetDateTime expiresAt) {
    Map<String, @Nullable Object> wire = new LinkedHashMap<>();
    wire.put("access_token", Objects.requireNonNull(token, "token"));
    return new AccessToken(
        Secret.of(token),
        null,
        null,
        null,
        null,
        null,
        null,
        issuedAt,
        expiresAt,
        Redactor.redactMap(wire));
  }

  /**
   * Parses a {@code GenAcsTok} success body received at {@code issuedAt}. Unknown keys are kept
   * ({@link #extra()}); {@link #raw()} is the body with the secrets masked.
   *
   * @param wire the response object
   * @param issuedAt the local time at receipt
   * @return the token
   * @throws ResponseParseException when {@code access_token} is not a string or another field
   *     cannot be read; the message names the fields, never their values
   */
  public static AccessToken fromResponse(Map<?, ?> wire, OffsetDateTime issuedAt) {
    Set<String> failed = new TreeSet<>();
    Object token = wire.get("access_token");
    if (!(token instanceof String)) {
      failed.add("access_token");
    }
    Secret susertoken = secret(wire, "susertoken", failed);
    Secret refreshToken = secret(wire, "refresh_token", failed);
    String expiresIn = text(wire, "expires_in", failed);
    String userId = text(wire, "uid", failed);
    String accountId = text(wire, "actid", failed);
    String uname = text(wire, "uname", failed);
    Map<String, @Nullable Object> raw = Redactor.redactMap(wire);
    if (!failed.isEmpty()) {
      throw new ResponseParseException(
          "Could not parse " + ENDPOINT + " response (fields: " + String.join(", ", failed) + ")",
          ENDPOINT,
          null,
          body(wire, raw));
    }
    return new AccessToken(
        Secret.of((String) Objects.requireNonNull(token)),
        susertoken,
        refreshToken,
        expiresIn,
        userId,
        accountId,
        uname,
        issuedAt,
        Expiry.next(issuedAt),
        raw);
  }

  /**
   * The redacted body as JSON with every number as its wire text (never expanded, so the text stays
   * the size order of the body), or as text ({@code raw}) when it holds a value JSON cannot
   * express.
   */
  private static String body(Map<?, ?> wire, Map<String, @Nullable Object> raw) {
    try {
      return JsonWriter.write(Redactor.redactWireMap(wire));
    } catch (IllegalArgumentException e) {
      return String.valueOf(raw);
    }
  }

  private static @Nullable Secret secret(Map<?, ?> wire, String key, Set<String> failed) {
    Object value = wire.get(key);
    if (value == null) {
      return null;
    }
    if (value instanceof String s) {
      return Secret.of(s);
    }
    failed.add(key);
    return null;
  }

  private static @Nullable String text(Map<?, ?> wire, String key, Set<String> failed) {
    try {
      return FieldTypes.str(wire.get(key));
    } catch (FieldParseException e) {
      failed.add(key);
      return null;
    }
  }

  /** {@return the access token (sent as {@code Authorization: Bearer <token>})} */
  public Secret accessToken() {
    return accessToken;
  }

  /** {@return the {@code susertoken}, or {@code null}} */
  public @Nullable Secret susertoken() {
    return susertoken;
  }

  /** {@return the {@code refresh_token}, or {@code null} (there is no refresh endpoint)} */
  public @Nullable Secret refreshToken() {
    return refreshToken;
  }

  /** {@return the server's {@code expires_in} as sent, or {@code null}; not used for expiry} */
  public @Nullable String expiresIn() {
    return expiresIn;
  }

  /** {@return the user id ({@code uid}), or {@code null}} */
  public @Nullable String userId() {
    return userId;
  }

  /** {@return the account id ({@code actid}), or {@code null}} */
  public @Nullable String accountId() {
    return accountId;
  }

  /** {@return the user name ({@code uname}), or {@code null}} */
  public @Nullable String uname() {
    return uname;
  }

  /** {@return when the token was issued (the local clock at receipt)} */
  public OffsetDateTime issuedAt() {
    return issuedAt;
  }

  /** {@return when the token expires: the first 06:00 IST after {@link #issuedAt()}} */
  public OffsetDateTime expiresAt() {
    return expiresAt;
  }

  /** {@return the wire object with the secrets masked (unmodifiable, in wire order)} */
  public Map<String, @Nullable Object> raw() {
    return raw;
  }

  /** {@return the wire keys this model does not name, with their (masked) values} */
  public Map<String, @Nullable Object> extra() {
    return extra;
  }

  /**
   * Whether the token has expired at {@code clock}'s current instant: {@code now >= expiresAt}.
   *
   * @param clock the clock to read
   * @return true once the expiry instant is reached
   */
  public boolean isExpired(Clock clock) {
    return !clock.instant().isBefore(expiresAt.toInstant());
  }

  /** {@return whether the token has expired now (the system clock)} */
  public boolean isExpired() {
    return isExpired(Clock.systemUTC());
  }

  /** {@return the user id and expiry; the token is masked} */
  @Override
  public String toString() {
    return "AccessToken(user_id=" + userId + ", expires_at=" + expiresAt + ", access_token=***)";
  }
}
