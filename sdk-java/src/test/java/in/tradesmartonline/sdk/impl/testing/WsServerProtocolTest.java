package in.tradesmartonline.sdk.impl.testing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.support.NetworkGuard;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The offline broker's RFC 6455 server at the frame level, over a raw loopback socket: the opening
 * handshake, masked client frames, fragmentation, ping/pong, the closing handshake and the protocol
 * errors that end a connection.
 */
@Timeout(30)
class WsServerProtocolTest {

  static final String RFC_KEY = "dGhlIHNhbXBsZSBub25jZQ==";
  private static final byte[] MASK = {0x37, (byte) 0xfa, 0x21, 0x3d};

  private final WsServer server = new WsServer(new BrokerState("OFFLINE01"));
  private final List<Socket> sockets = new ArrayList<>();

  @AfterEach
  void tearDown() throws IOException {
    for (Socket socket : sockets) {
      socket.close();
    }
    server.close();
  }

  // ------------------------------------------------------------------ helpers

  private Socket connect() throws IOException {
    URI uri = NetworkGuard.checkedUri(server.start().replace("ws://", "http://"));
    Socket socket = new Socket(uri.getHost(), uri.getPort());
    socket.setSoTimeout(10_000);
    sockets.add(socket);
    return socket;
  }

  /** A connection past the opening handshake. */
  private Socket open() throws IOException {
    Socket socket = connect();
    send(socket, handshake(RFC_KEY));
    assertThat(head(socket.getInputStream())).startsWith("HTTP/1.1 101 ");
    return socket;
  }

  static byte[] handshake(String key) {
    return ("GET /NorenWSAPI/ HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\n"
            + "Connection: Upgrade\r\nSec-WebSocket-Key: "
            + key
            + "\r\nSec-WebSocket-Version: 13\r\n\r\n")
        .getBytes(StandardCharsets.US_ASCII);
  }

  static void send(Socket socket, byte[] bytes) throws IOException {
    OutputStream out = socket.getOutputStream();
    out.write(bytes);
    out.flush();
  }

  static String head(InputStream in) throws IOException {
    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    while (!buffer.toString(StandardCharsets.ISO_8859_1).endsWith("\r\n\r\n")) {
      int b = in.read();
      if (b < 0) {
        break;
      }
      buffer.write(b);
    }
    return buffer.toString(StandardCharsets.ISO_8859_1);
  }

  /** A client frame: masked unless {@code masked} is false. */
  private static byte[] clientFrame(
      int first, byte[] payload, boolean masked, long declaredLength) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(first);
    int maskBit = masked ? 0x80 : 0;
    if (declaredLength < 126) {
      out.write(maskBit | (int) declaredLength);
    } else if (declaredLength < 65536) {
      out.write(maskBit | 126);
      out.write((int) (declaredLength >>> 8));
      out.write((int) declaredLength);
    } else {
      out.write(maskBit | 127);
      for (int shift = 56; shift >= 0; shift -= 8) {
        out.write((int) (declaredLength >>> shift));
      }
    }
    if (masked) {
      out.write(MASK, 0, 4);
      for (int i = 0; i < payload.length; i++) {
        out.write(payload[i] ^ MASK[i & 3]);
      }
    } else {
      out.write(payload, 0, payload.length);
    }
    return out.toByteArray();
  }

  static byte[] masked(int opcode, boolean fin, String text) {
    byte[] payload = text.getBytes(StandardCharsets.UTF_8);
    return clientFrame((fin ? 0x80 : 0) | opcode, payload, true, payload.length);
  }

  /** One server frame: opcode and payload; the server never masks. */
  record ServerFrame(int opcode, boolean fin, byte[] payload) {
    String text() {
      return new String(payload, StandardCharsets.UTF_8);
    }

    int closeCode() {
      return ((payload[0] & 0xff) << 8) | (payload[1] & 0xff);
    }
  }

  static ServerFrame read(InputStream in) throws IOException {
    int first = readByte(in);
    int second = readByte(in);
    assertThat(second & 0x80).as("a server frame is never masked").isZero();
    long length = second & 0x7f;
    if (length == 126) {
      length = ((long) readByte(in) << 8) | readByte(in);
    } else if (length == 127) {
      length = 0;
      for (int i = 0; i < 8; i++) {
        length = (length << 8) | readByte(in);
      }
    }
    byte[] payload = in.readNBytes((int) length);
    return new ServerFrame(first & 0x0f, (first & 0x80) != 0, payload);
  }

  private static int readByte(InputStream in) throws IOException {
    int b = in.read();
    if (b < 0) {
      throw new EOFException();
    }
    return b;
  }

  /**
   * The connection ends: end of stream or a reset, never more bytes and never the read timeout
   * (which would mean the server left it open).
   */
  static void assertEnds(InputStream in) {
    try {
      assertThat(in.read()).as("the connection ends").isEqualTo(-1);
    } catch (SocketTimeoutException open) {
      throw new AssertionError("the server left the connection open", open);
    } catch (IOException reset) {
      // connection reset: an abrupt end
    }
  }

  // ------------------------------------------------------------------ the opening handshake

  @Test
  void theAcceptValueIsTheRfcExample() {
    // RFC 6455 §1.3: this key's accept value.
    assertThat(WsFrames.accept(RFC_KEY)).isEqualTo("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=");
  }

  @Test
  void anUpgradeIsAnsweredWith101AndTheAcceptHeader() throws IOException {
    Socket socket = connect();
    send(socket, handshake(RFC_KEY));
    String head = head(socket.getInputStream());
    assertThat(head).startsWith("HTTP/1.1 101 Switching Protocols\r\n");
    assertThat(WsFrames.header(head, "sec-websocket-accept"))
        .isEqualTo("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=");
    assertThat(WsFrames.header(head, "Upgrade")).isEqualToIgnoringCase("websocket");
    assertThat(WsFrames.header(head, "Sec-WebSocket-Extensions")).isNull();
  }

  @Test
  void aRequestThatIsNotAnUpgradeGets400AndTheConnectionEnds() throws IOException {
    Socket socket = connect();
    send(
        socket,
        "GET /NorenWSAPI/ HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
    InputStream in = socket.getInputStream();
    assertThat(head(in)).startsWith("HTTP/1.1 400 ");
    assertEnds(in);
  }

  // ------------------------------------------------------------------ frames

  @Test
  void aMaskedTextMessageIsAnswered() throws IOException {
    Socket socket = open();
    send(socket, masked(WsFrames.TEXT, true, "{\"t\":\"a\",\"uid\":\"OFFLINE01\"}"));
    ServerFrame ack = read(socket.getInputStream());
    assertThat(ack.opcode()).isEqualTo(WsFrames.TEXT);
    assertThat(ack.fin()).isTrue();
    assertThat(ack.text()).contains("\"t\":\"ak\"").contains("\"s\":\"OK\"");
  }

  @Test
  void aFragmentedMessageIsReassembledAndAPingBetweenItsFragmentsIsAnswered() throws IOException {
    Socket socket = open();
    send(socket, masked(WsFrames.TEXT, false, "{\"t\":"));
    send(socket, masked(WsFrames.PING, true, "probe"));
    send(socket, masked(WsFrames.CONTINUATION, true, "\"h\"}"));
    InputStream in = socket.getInputStream();
    ServerFrame pong = read(in);
    assertThat(pong.opcode()).isEqualTo(WsFrames.PONG);
    assertThat(pong.text()).isEqualTo("probe");
    assertThat(read(in).text()).contains("\"t\":\"hk\"");
  }

  @Test
  void aCloseIsEchoedWithItsCodeAndTheConnectionEnds() throws IOException {
    Socket socket = open();
    byte[] code = {0x03, (byte) 0xe9}; // 1001 going away
    send(socket, clientFrame(0x80 | WsFrames.CLOSE, code, true, code.length));
    InputStream in = socket.getInputStream();
    ServerFrame close = read(in);
    assertThat(close.opcode()).isEqualTo(WsFrames.CLOSE);
    assertThat(close.closeCode()).isEqualTo(1001);
    assertEnds(in);
  }

  @Test
  void aCloseWithoutACodeIsAnsweredWithNormalClosure() throws IOException {
    Socket socket = open();
    send(socket, clientFrame(0x80 | WsFrames.CLOSE, new byte[0], true, 0));
    assertThat(read(socket.getInputStream()).closeCode()).isEqualTo(1000);
  }

  @Test
  void anUnmaskedClientFrameIsAProtocolError() throws IOException {
    Socket socket = open();
    byte[] payload = "{\"t\":\"h\"}".getBytes(StandardCharsets.UTF_8);
    send(socket, clientFrame(0x80 | WsFrames.TEXT, payload, false, payload.length));
    InputStream in = socket.getInputStream();
    ServerFrame close = read(in);
    assertThat(close.opcode()).isEqualTo(WsFrames.CLOSE);
    assertThat(close.closeCode()).isEqualTo(1002);
    assertEnds(in);
  }

  @Test
  void reservedBitsAreAProtocolError() throws IOException {
    Socket socket = open();
    byte[] payload = "{}".getBytes(StandardCharsets.UTF_8);
    send(socket, clientFrame(0x80 | 0x40 | WsFrames.TEXT, payload, true, payload.length));
    assertThat(read(socket.getInputStream()).closeCode()).isEqualTo(1002);
  }

  @Test
  void aFragmentedOrOversizedControlFrameIsAProtocolError() throws IOException {
    Socket fragmented = open();
    send(fragmented, masked(WsFrames.PING, false, "x"));
    assertThat(read(fragmented.getInputStream()).closeCode()).isEqualTo(1002);

    Socket oversized = open();
    byte[] big = new byte[126];
    send(oversized, clientFrame(0x80 | WsFrames.PING, big, true, big.length));
    assertThat(read(oversized.getInputStream()).closeCode()).isEqualTo(1002);
  }

  @Test
  void aContinuationWithoutAStartOrATextInsideAMessageIsAProtocolError() throws IOException {
    Socket orphan = open();
    send(orphan, masked(WsFrames.CONTINUATION, true, "x"));
    assertThat(read(orphan.getInputStream()).closeCode()).isEqualTo(1002);

    Socket interleaved = open();
    send(interleaved, masked(WsFrames.TEXT, false, "{"));
    send(interleaved, masked(WsFrames.TEXT, true, "}"));
    assertThat(read(interleaved.getInputStream()).closeCode()).isEqualTo(1002);
  }

  @Test
  void anUnknownOpcodeIsAProtocolError() throws IOException {
    Socket socket = open();
    send(socket, masked(0x3, true, "x"));
    assertThat(read(socket.getInputStream()).closeCode()).isEqualTo(1002);
  }

  @Test
  void aFrameOrMessageOverOneMebibyteIsTooBig() throws IOException {
    Socket frame = open();
    // Only the header: the server refuses on the declared length, before any payload.
    byte[] header = Arrays.copyOf(clientFrame(0x80 | WsFrames.TEXT, new byte[0], true, 0), 2);
    header[1] = (byte) (0x80 | 127);
    ByteArrayOutputStream declared = new ByteArrayOutputStream();
    declared.write(header, 0, 2);
    long length = WsFrames.MAX_PAYLOAD + 1L;
    for (int shift = 56; shift >= 0; shift -= 8) {
      declared.write((int) (length >>> shift));
    }
    send(frame, declared.toByteArray());
    assertThat(read(frame.getInputStream()).closeCode()).isEqualTo(1009);

    Socket message = open();
    byte[] half = new byte[WsFrames.MAX_PAYLOAD / 2 + 1];
    send(message, clientFrame(WsFrames.TEXT, half, true, half.length));
    send(message, clientFrame(WsFrames.CONTINUATION, half, true, half.length));
    assertThat(read(message.getInputStream()).closeCode()).isEqualTo(1009);
  }

  @Test
  void textThatIsNotAJsonObjectIsIgnored() throws IOException {
    Socket socket = open();
    send(socket, masked(WsFrames.TEXT, true, "not json"));
    send(socket, masked(WsFrames.TEXT, true, "[1,2]"));
    send(socket, masked(WsFrames.TEXT, true, "{\"t\":\"nope\"}"));
    send(socket, masked(WsFrames.TEXT, true, "{\"t\":\"h\"}"));
    assertThat(read(socket.getInputStream()).text()).contains("\"t\":\"hk\"");
  }

  @Test
  void serverFramesUseTheShortestLengthEncoding() {
    assertThat(WsFrames.frame(WsFrames.TEXT, new byte[125])).hasSize(2 + 125);
    byte[] medium = WsFrames.frame(WsFrames.TEXT, new byte[126]);
    assertThat(medium).hasSize(4 + 126);
    assertThat(medium[1]).isEqualTo((byte) 126);
    assertThat(((medium[2] & 0xff) << 8) | (medium[3] & 0xff)).isEqualTo(126);
    byte[] large = WsFrames.frame(WsFrames.TEXT, new byte[65536]);
    assertThat(large).hasSize(10 + 65536);
    assertThat(large[1]).isEqualTo((byte) 127);
    assertThat(large[7]).isEqualTo((byte) 0x01); // 65536 = 0x00..0001_0000
    assertThat(large[0]).isEqualTo((byte) 0x81); // FIN + text
  }

  // ------------------------------------------------------------------ lifecycle

  @Test
  void dropAllCutsEveryConnectionWithoutAClosingHandshake() throws IOException {
    Socket first = open();
    send(first, masked(WsFrames.TEXT, true, "{\"t\":\"h\"}"));
    assertThat(read(first.getInputStream()).text()).contains("hk");
    // Right after its 101: a drop must cut a connection whose handshake just finished too.
    Socket second = open();
    server.dropAll();
    for (Socket socket : List.of(first, second)) {
      // A reset or end of stream; never a close frame, never left open.
      assertEnds(socket.getInputStream());
    }
    // The server still accepts new connections after a drop.
    Socket again = open();
    send(again, masked(WsFrames.TEXT, true, "{\"t\":\"h\"}"));
    assertThat(read(again.getInputStream()).text()).contains("hk");
  }

  @Test
  void aDropRightAfterAHandshakeAlwaysCutsThatConnection() throws IOException {
    // The connection must be registered before its 101 is sent; otherwise a drop the client
    // makes right after its handshake misses it (it did about one time in six).
    for (int i = 0; i < 25; i++) {
      Socket socket = open();
      socket.setSoTimeout(3_000);
      server.dropAll();
      assertEnds(socket.getInputStream());
    }
  }

  @Test
  void closeEndsTheConnectionsAndRefusesAStart() throws IOException {
    String url = server.start();
    assertThat(server.start()).isEqualTo(url); // one port per server
    Socket socket = open();
    server.close();
    assertEnds(socket.getInputStream());
    // (Not "the port refuses a connection": test classes run in parallel in this JVM, and a
    // freed loopback port can be bound again at once by another test's server.)
    assertThatThrownBy(server::start)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("closed");
    server.close(); // idempotent
    assertThat(server.toString()).contains("closed");
  }
}
