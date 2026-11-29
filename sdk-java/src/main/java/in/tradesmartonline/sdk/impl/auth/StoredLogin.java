package in.tradesmartonline.sdk.impl.auth;

import in.tradesmartonline.sdk.AccessToken;
import in.tradesmartonline.sdk.Secret;
import java.time.OffsetDateTime;
import java.util.Objects;

/**
 * A login in the shared token file (sdk-behaviour.md §6.5). {@code toString()} masks the token
 * ({@link Secret}).
 *
 * @param clientId the client id, as the server spells it
 * @param accessToken the access token
 * @param issuedAt when the token was issued (written with its own offset)
 * @param expiresAt when it expires; read back capped at the first 06:00 IST after {@code issuedAt}
 */
public record StoredLogin(
    String clientId, Secret accessToken, OffsetDateTime issuedAt, OffsetDateTime expiresAt) {

  /** Checks that no component is null. */
  public StoredLogin {
    Objects.requireNonNull(clientId, "clientId");
    Objects.requireNonNull(accessToken, "accessToken");
    Objects.requireNonNull(issuedAt, "issuedAt");
    Objects.requireNonNull(expiresAt, "expiresAt");
  }

  /** {@return the login as an {@link AccessToken}, so the 06:00 IST check applies} */
  public AccessToken toAccessToken() {
    return AccessToken.of(accessToken.reveal(), issuedAt, expiresAt);
  }
}
