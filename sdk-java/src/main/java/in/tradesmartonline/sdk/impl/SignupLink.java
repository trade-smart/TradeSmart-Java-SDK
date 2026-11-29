package in.tradesmartonline.sdk.impl;

import java.util.Set;

/**
 * The tagged "open an account" link shown to people who have no TradeSmart account yet. Every place
 * that shows it (the README files, the getting-started page and the login command) uses this URL,
 * so the tags stay identical. It never appears in an exception message or a log line. Not API:
 * {@code impl} is not exported.
 */
public final class SignupLink {

  /** The places the link is shown; each gets its own {@code utm_content} tag. */
  public static final Set<String> PLACES = Set.of("registry", "readme", "getting_started", "cli");

  private static final String BASE = "https://signup.tradesmartonline.in/";

  private SignupLink() {}

  /**
   * The signup URL tagged with this SDK and the place it is shown.
   *
   * @param place one of {@link #PLACES}
   * @return the URL
   * @throws IllegalArgumentException for any other place
   */
  public static String url(String place) {
    if (!PLACES.contains(place)) {
      throw new IllegalArgumentException("unknown signup link place: " + place);
    }
    return BASE
        + "?utm_source=JavaSDK&utm_medium=Organic&utm_campaign=SDK_Open_Demat&utm_content="
        + place
        + "&channel=Organic&platform=web";
  }
}
