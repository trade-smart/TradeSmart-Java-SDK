package in.tradesmartonline.sdk.impl.auth;

import in.tradesmartonline.sdk.AccessToken;
import in.tradesmartonline.sdk.Secret;
import java.nio.file.Path;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * What {@code fromEnv} builds a client or stream from (sdk-behaviour.md §6.4). At most one of
 * {@link #envToken()} and {@link #savedToken()} is set. {@code toString()} masks every secret.
 *
 * @param clientId the client id
 * @param envToken the token of {@code TRADESMART_ACCESS_TOKEN} (stripped), or {@code null}
 * @param savedToken the saved login's token (so the 06:00 IST check applies), or {@code null}
 * @param appKey {@code TRADESMART_APP_KEY}, or {@code null} (always for a stream)
 * @param secretKey {@code TRADESMART_SECRET_KEY}, or {@code null} (always for a stream)
 * @param tokenFile the token file in use; {@code null} only when it was not needed (both the client
 *     id and the token came from the environment) and its location is unknown (no home folder in
 *     the environment)
 * @param missingTokenReason why there is no token (never secret), or {@code null} when there is one
 * @param missingTokenError the message of the error the first authenticated call raises without a
 *     token (the reason, the login hint unless the reason names the login command, and the notes of
 *     §6.8 at the very end), or {@code null} when there is a token
 */
public record ResolvedCredentials(
    String clientId,
    @Nullable Secret envToken,
    @Nullable AccessToken savedToken,
    @Nullable Secret appKey,
    @Nullable Secret secretKey,
    @Nullable Path tokenFile,
    @Nullable String missingTokenReason,
    @Nullable String missingTokenError) {

  /** Checks the required components. */
  public ResolvedCredentials {
    Objects.requireNonNull(clientId, "clientId");
  }

  /** {@return whether a token was found} */
  public boolean hasToken() {
    return envToken != null || savedToken != null;
  }
}
