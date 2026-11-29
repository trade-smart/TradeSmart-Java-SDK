import in.tradesmartonline.sdk.AccessToken;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.models.UserDetails;

/**
 * Your own login flow (read-only): prints the TradeSmart login page, then exchanges the one-time
 * code from the redirect for a token and reads the profile.
 *
 * <p>Set TRADESMART_CLIENT_ID, TRADESMART_APP_KEY and TRADESMART_SECRET_KEY, run once without
 * arguments to get the login URL, log in in a browser, then run again with the {@code code} value
 * of the redirect URL as the argument. The code is single-use. The token is never printed; it is
 * valid until the next 06:00 IST.
 *
 * <pre>java -cp tradesmart-2.1.1.jar:slf4j-api-2.jar Login.java [code]</pre>
 */
public class Login {
  public static void main(String[] args) {
    String clientId = System.getenv("TRADESMART_CLIENT_ID");
    if (clientId == null || clientId.isBlank()) {
      System.err.println("Set TRADESMART_CLIENT_ID, TRADESMART_APP_KEY and TRADESMART_SECRET_KEY");
      return;
    }
    TradeSmart.Options options =
        TradeSmart.Options.builder()
            .appKey(System.getenv("TRADESMART_APP_KEY"))
            .secretKey(System.getenv("TRADESMART_SECRET_KEY"))
            .build();
    try (TradeSmart client = new TradeSmart(clientId.strip(), options)) {
      if (args.length == 0) {
        System.out.println("Log in here, then run again with the code: " + client.loginUrl());
        return;
      }
      AccessToken token = client.generateSession(args[0]);
      System.out.println("Logged in; the token expires at " + token.expiresAt());
      UserDetails profile = client.profile();
      System.out.println("Hello " + profile.uname() + " (" + profile.userId() + ")");
    }
  }
}
