package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import in.tradesmartonline.sdk.support.NetworkGuard;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;

class NetworkGuardTest {

  @Test
  void requestToANonLoopbackHostFails() {
    HttpClient client = HttpClient.newHttpClient();
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("https://example.com/"))
            .timeout(Duration.ofSeconds(10))
            .build();

    assertThatThrownBy(() -> client.send(request, HttpResponse.BodyHandlers.discarding()))
        .isInstanceOf(IOException.class);
  }

  @Test
  @EnabledForJreRange(min = JRE.JAVA_18)
  void requestToANonLoopbackHostIsRefusedByTheInJvmGuard() {
    HttpClient client = HttpClient.newHttpClient();
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("https://http-check.example.com/"))
            .timeout(Duration.ofSeconds(10))
            .build();

    // HttpClient resolves through InetSocketAddress, which drops the resolver's exception (the
    // root cause is a bare UnresolvedAddressException), so the guard's refusal record is checked.
    assertThatThrownBy(() -> client.send(request, HttpResponse.BodyHandlers.discarding()))
        .isInstanceOf(IOException.class);
    assertThat(NetworkGuard.wasRefused("http-check.example.com")).isTrue();
  }

  @Test
  @EnabledForJreRange(min = JRE.JAVA_18)
  void resolverRefusesNonLoopbackNamesBeforeAnyLookup() {
    assertThatThrownBy(() -> InetAddress.getByName("example.com"))
        .isInstanceOf(UnknownHostException.class)
        .hasMessageContaining("network is blocked in tests: example.com");
  }

  @Test
  @EnabledForJreRange(min = JRE.JAVA_18)
  void aRepeatedLookupIsRefusedByTheGuardAgainNotByACachedFailure() {
    for (int attempt = 1; attempt <= 2; attempt++) {
      assertThatThrownBy(() -> InetAddress.getByName("repeat-check.example.com"))
          .as("attempt %d", attempt)
          .isInstanceOf(UnknownHostException.class)
          .hasMessageContaining("network is blocked in tests: repeat-check.example.com");
    }
  }

  @Test
  void resolverStillResolvesLocalhost() throws UnknownHostException {
    assertThat(InetAddress.getByName("localhost").isLoopbackAddress()).isTrue();
  }

  @Test
  void checkedUriRejectsANonLoopbackHost() {
    assertThatThrownBy(() -> NetworkGuard.checkedUri("https://example.com/v2/"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("network is blocked in tests: example.com");
  }

  @Test
  void checkedUriAcceptsLoopbackHosts() {
    assertThat(NetworkGuard.checkedUri("http://127.0.0.1:8080/v2/"))
        .isEqualTo(URI.create("http://127.0.0.1:8080/v2/"));
    assertThat(NetworkGuard.checkedUri("http://localhost:1/")).hasHost("localhost");
    assertThat(NetworkGuard.checkedUri("ws://[::1]:9000/ws")).hasPort(9000);
  }

  @Test
  void loopbackRequestSucceeds() throws Exception {
    HttpServer server =
        HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext(
        "/",
        exchange -> {
          byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, body.length);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
          }
        });
    server.start();
    try {
      URI uri = NetworkGuard.checkedUri("http://127.0.0.1:" + server.getAddress().getPort() + "/");
      HttpResponse<String> response =
          HttpClient.newHttpClient()
              .send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofString());

      assertThat(response.statusCode()).isEqualTo(200);
      assertThat(response.body()).isEqualTo("ok");
    } finally {
      server.stop(0);
    }
  }
}
