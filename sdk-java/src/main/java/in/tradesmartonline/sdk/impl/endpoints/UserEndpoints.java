package in.tradesmartonline.sdk.impl.endpoints;

import in.tradesmartonline.sdk.impl.call.CallSpec;
import in.tradesmartonline.sdk.impl.call.ClientCore;
import in.tradesmartonline.sdk.impl.models.Specs;
import in.tradesmartonline.sdk.models.UserDetails;
import in.tradesmartonline.sdk.params.Expect;

/** {@code UserDetails} (sdk-behaviour.md §2.3; Python {@code endpoints/user.py}). Not API. */
public final class UserEndpoints {

  private static final String USER_DETAILS = "UserDetails";

  private UserEndpoints() {}

  /**
   * {@code profile()}: {@code uid}.
   *
   * @param core the client core
   * @return the call
   */
  public static CallSpec<UserDetails> profile(ClientCore core) {
    return Reads.read(
        USER_DETAILS,
        Reads.payload("uid", core.clientId()),
        Expect.OBJECT,
        false,
        Reads.object(core, USER_DETAILS, Specs.USER_DETAILS));
  }
}
