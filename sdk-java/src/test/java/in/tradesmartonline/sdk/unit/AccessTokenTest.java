package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.AccessToken;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.Secret;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.ResponseParseException;
import in.tradesmartonline.sdk.impl.auth.AuthorizeUrl;
import in.tradesmartonline.sdk.impl.auth.Expiry;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** {@link Secret}, {@link AccessToken} (§6.3, §7.2) and the authorize URL (§6.1). */
class AccessTokenTest {

  private static final OffsetDateTime ISSUED = OffsetDateTime.parse("2026-11-10T09:15:30+05:30");

  @Test
  void secretNeverShowsItsValue() {
    Secret secret = Secret.of("synthetic-secret");
    assertThat(secret.toString()).isEqualTo("***");
    assertThat(secret.reveal()).isEqualTo("synthetic-secret");
    assertThat(secret).isEqualTo(Secret.of("synthetic-secret")).isNotEqualTo(Secret.of("other"));
    assertThat(secret.hashCode()).isEqualTo(Secret.of("synthetic-secret").hashCode());
  }

  @Test
  void ofComputesTheExpiryAndHidesTheToken() {
    AccessToken token = AccessToken.of("synthetic-token", ISSUED);
    assertThat(token.accessToken().reveal()).isEqualTo("synthetic-token");
    assertThat(token.issuedAt()).isEqualTo(ISSUED);
    assertThat(token.expiresAt()).isEqualTo(Expiry.next(ISSUED));
    assertThat(token.toString()).doesNotContain("synthetic-token").contains("access_token=***");
    assertThat(token.raw()).containsEntry("access_token", "***");
    assertThat(token.isExpired(Clock.fixed(ISSUED.toInstant(), ZoneOffset.UTC))).isFalse();
  }

  @Test
  void fromResponseParsesTheModelAndRedactsRaw() {
    Map<?, ?> wire =
        (Map<?, ?>)
            JsonReader.parse(
                "{\"stat\": \"Ok\", \"access_token\": \"synthetic-token\","
                    + " \"susertoken\": \"synthetic-user-token\", \"refresh_token\": \"r1\","
                    + " \"expires_in\": 3600, \"uid\": \"SYNTH01\", \"actid\": \"SYNTH01\","
                    + " \"uname\": \"Synthetic\", \"other\": \"kept\"}");
    assertThat(wire).isNotNull();
    AccessToken token = AccessToken.fromResponse(wire, ISSUED);
    assertThat(token.accessToken().reveal()).isEqualTo("synthetic-token");
    Secret susertoken = token.susertoken();
    assertThat(susertoken).isNotNull();
    assertThat(susertoken.reveal()).isEqualTo("synthetic-user-token");
    assertThat(token.refreshToken()).isEqualTo(Secret.of("r1"));
    assertThat(token.expiresIn()).isEqualTo("3600");
    assertThat(token.userId()).isEqualTo("SYNTH01");
    assertThat(token.accountId()).isEqualTo("SYNTH01");
    assertThat(token.uname()).isEqualTo("Synthetic");
    assertThat(token.expiresAt()).isEqualTo(Expiry.next(ISSUED));
    assertThat(token.raw())
        .containsEntry("access_token", "***")
        .containsEntry("susertoken", "***")
        .containsEntry("refresh_token", "***")
        .containsEntry("uid", "SYNTH01")
        .containsEntry("other", "kept");
    assertThat(token.extra()).containsOnlyKeys("stat", "other");
    assertThat(token.toString())
        .doesNotContain("synthetic-token")
        .doesNotContain("synthetic-user-token");
  }

  @Test
  void fromResponseWithoutAStringTokenIsAParseErrorNamingTheField() {
    Map<String, Object> wire = new LinkedHashMap<>();
    wire.put("stat", "Ok");
    wire.put("uid", "SYNTH01");
    assertThatThrownBy(() -> AccessToken.fromResponse(wire, ISSUED))
        .isExactlyInstanceOf(ResponseParseException.class)
        .hasMessage("Could not parse GenAcsTok response (fields: access_token)");
  }

  @Test
  void theAuthorizeUrlPercentEncodesTheAppKey() {
    ClientConfig config =
        ClientConfig.builder().authorizeUrl("https://login.example.test/authorize").build();
    assertThat(AuthorizeUrl.build(config, "AB C/+&=?~_.-é"))
        .isEqualTo(
            "https://login.example.test/authorize?client_id=AB%20C%2F%2B%26%3D%3F~_.-%C3%A9");
    assertThat(AuthorizeUrl.build(ClientConfig.defaults(), "APPKEY1"))
        .isEqualTo(
            "https://v2api.tradesmartonline.in/OAuthlogin/authorize/oauth?client_id=APPKEY1");
    assertThatThrownBy(() -> AuthorizeUrl.build(config, ""))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessage("app_key must not be empty");
  }
}
