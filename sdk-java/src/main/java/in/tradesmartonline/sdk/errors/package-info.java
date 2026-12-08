/**
 * The SDK's exceptions (sdk-behaviour.md §4.1). Every one is unchecked and extends {@link
 * in.tradesmartonline.sdk.errors.TradeSmartException}.
 *
 * <pre>
 * TradeSmartException
 * ├── ConfigurationException
 * ├── RequestValidationException
 * ├── SubscriptionLimitException
 * ├── TransportException
 * │   ├── NetworkException
 * │   └── RequestTimeoutException
 * ├── OrderStatusUnknownException
 * ├── APIException
 * │   ├── AuthenticationException
 * │   ├── RateLimitException
 * │   ├── NotFoundException
 * │   ├── ServerException
 * │   └── OrderRejectedException
 * │       └── PriceBandException
 * └── ResponseParseException
 * </pre>
 *
 * <p>Messages, response bodies and {@code raw} values are redacted (sdk-behaviour.md §13): tokens,
 * secret keys, checksums and auth codes never appear in them. No exception here chains the
 * underlying exception of a REST call, whose message could hold raw values or request headers.
 */
package in.tradesmartonline.sdk.errors;
