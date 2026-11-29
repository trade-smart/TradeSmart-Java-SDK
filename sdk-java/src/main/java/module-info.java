/**
 * The TradeSmart SDK for Java: clients for the TradeSmart API V2 (REST and WebSocket).
 *
 * <p>Only the packages exported here are API. {@code in.tradesmartonline.sdk.impl} and its
 * sub-packages are internal.
 */
module in.tradesmartonline.sdk {
  // transitive: TradeSmart.Options takes a caller-built java.net.http.HttpClient.
  requires transitive java.net.http;
  requires org.slf4j;
  // transitive: the exported API carries @Nullable (javac -Xlint:exports); static: not needed at
  // run time.
  requires static transitive org.jspecify;
  // static: only the login command (the non-exported cli package) serves HTTP; java -jar runs it
  // on the class path, where a full JDK always has the module.
  requires static jdk.httpserver;
  // static: the login command turns off the JDK HTTP server's logger (it logs the request line,
  // which carries the login code); always present for java -jar.
  requires static java.logging;

  exports in.tradesmartonline.sdk;
  exports in.tradesmartonline.sdk.errors;
  exports in.tradesmartonline.sdk.models;
  exports in.tradesmartonline.sdk.enums;
  exports in.tradesmartonline.sdk.stream;
  exports in.tradesmartonline.sdk.params;
  exports in.tradesmartonline.sdk.greeks;
  exports in.tradesmartonline.sdk.analytics;
  exports in.tradesmartonline.sdk.testing;
}
