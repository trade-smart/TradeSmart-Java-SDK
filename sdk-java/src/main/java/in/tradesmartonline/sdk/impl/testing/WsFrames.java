package in.tradesmartonline.sdk.impl.testing;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * The RFC 6455 pieces the offline broker's stream server needs: the opening handshake, reading a
 * masked client frame, writing an unmasked server frame. No extensions and no subprotocols. Not
 * API.
 */
final class WsFrames {

  static final int CONTINUATION = 0x0;
  static final int TEXT = 0x1;
  static final int BINARY = 0x2;
  static final int CLOSE = 0x8;
  static final int PING = 0x9;
  static final int PONG = 0xA;

  /** RFC 6455 close codes the server sends. */
  static final int NORMAL = 1000;

  static final int PROTOCOL_ERROR = 1002;
  static final int TOO_BIG = 1009;

  /** The largest frame or message the server accepts (the client's frames are a few hundred B). */
  static final int MAX_PAYLOAD = 1 << 20;

  private static final String ACCEPT_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
  private static final int MAX_HANDSHAKE = 16 * 1024;

  private WsFrames() {}

  /** One frame as received (payload unmasked). */
  static final class Frame {
    private final boolean fin;
    private final int opcode;
    private final byte[] payload;

    Frame(boolean fin, int opcode, byte[] payload) {
      this.fin = fin;
      this.opcode = opcode;
      this.payload = payload;
    }

    /** {@return whether it ends its message} */
    boolean fin() {
      return fin;
    }

    /** {@return the opcode} */
    int opcode() {
      return opcode;
    }

    /** {@return the payload (the frame's own array; read it, never keep it)} */
    byte[] payload() {
      return payload;
    }
  }

  /** A client frame that breaks RFC 6455: the server closes the connection with {@code code}. */
  static final class ProtocolError extends IOException {
    private static final long serialVersionUID = 1L;

    /** The close code to send. */
    final int code;

    ProtocolError(int code, String message) {
      super(message);
      this.code = code;
    }
  }

  /**
   * Reads the HTTP request head of the opening handshake (up to the empty line).
   *
   * @param in the connection
   * @return the head, ISO-8859-1 decoded
   * @throws IOException when the connection ends first or the head is too long
   */
  static String readHandshake(InputStream in) throws IOException {
    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    int matched = 0;
    byte[] end = {'\r', '\n', '\r', '\n'};
    while (matched < 4) {
      int b = in.read();
      if (b < 0) {
        throw new EOFException("handshake ended early");
      }
      buffer.write(b);
      matched = b == end[matched] ? matched + 1 : (b == '\r' ? 1 : 0);
      if (buffer.size() > MAX_HANDSHAKE) {
        throw new IOException("handshake too long");
      }
    }
    return buffer.toString(StandardCharsets.ISO_8859_1);
  }

  /**
   * The first value of a header of a request head, any case.
   *
   * @param head the request head
   * @param name the header name
   * @return the trimmed value, or {@code null}
   */
  static @Nullable String header(String head, String name) {
    String[] lines = head.split("\r\n", -1);
    for (int i = 1; i < lines.length; i++) {
      int colon = lines[i].indexOf(':');
      if (colon > 0 && lines[i].substring(0, colon).trim().equalsIgnoreCase(name)) {
        return lines[i].substring(colon + 1).trim();
      }
    }
    return null;
  }

  /**
   * Whether {@code head} is a WebSocket opening handshake: a GET with {@code Upgrade: websocket}
   * and a {@code Sec-WebSocket-Key}.
   *
   * @param head the request head
   * @return true when it is
   */
  static boolean isUpgrade(String head) {
    String upgrade = header(head, "Upgrade");
    return head.startsWith("GET ")
        && upgrade != null
        && upgrade.toLowerCase(Locale.ROOT).contains("websocket")
        && header(head, "Sec-WebSocket-Key") != null;
  }

  /**
   * The {@code 101} answer to an opening handshake.
   *
   * @param key the client's {@code Sec-WebSocket-Key}
   * @return the response head
   */
  static byte[] switchingProtocols(String key) {
    return ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
            + "Sec-WebSocket-Accept: "
            + accept(key)
            + "\r\n\r\n")
        .getBytes(StandardCharsets.US_ASCII);
  }

  /** The answer to a request that is not a WebSocket handshake. */
  static byte[] badRequest() {
    return "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        .getBytes(StandardCharsets.US_ASCII);
  }

  /**
   * {@code Sec-WebSocket-Accept} for a key: base64(SHA-1(key + GUID)).
   *
   * @param key the client's key
   * @return the accept value
   */
  static String accept(String key) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-1")
              .digest((key + ACCEPT_GUID).getBytes(StandardCharsets.US_ASCII));
      return Base64.getEncoder().encodeToString(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-1 is not available", e);
    }
  }

  /**
   * Reads one client frame. A client frame must be masked (RFC 6455 §5.1); reserved bits must be
   * clear (no extension was agreed); a control frame is never fragmented and carries at most 125
   * bytes.
   *
   * @param in the connection
   * @return the frame, payload unmasked
   * @throws ProtocolError for a frame that breaks those rules or is larger than {@link
   *     #MAX_PAYLOAD}
   * @throws IOException when the connection ends
   */
  static Frame read(InputStream in) throws IOException {
    int first = readByte(in);
    int second = readByte(in);
    boolean fin = (first & 0x80) != 0;
    int opcode = first & 0x0f;
    if ((first & 0x70) != 0) {
      throw new ProtocolError(PROTOCOL_ERROR, "reserved bits set");
    }
    if ((second & 0x80) == 0) {
      throw new ProtocolError(PROTOCOL_ERROR, "unmasked client frame");
    }
    long length = second & 0x7f;
    if (length == 126) {
      length = ((long) readByte(in) << 8) | readByte(in);
    } else if (length == 127) {
      length = 0;
      for (int i = 0; i < 8; i++) {
        length = (length << 8) | readByte(in);
      }
    }
    boolean control = (opcode & 0x8) != 0;
    if (control && (!fin || length > 125)) {
      throw new ProtocolError(PROTOCOL_ERROR, "bad control frame");
    }
    if (length < 0 || length > MAX_PAYLOAD) {
      throw new ProtocolError(TOO_BIG, "frame too large");
    }
    byte[] mask = new byte[4];
    readFully(in, mask);
    byte[] payload = new byte[(int) length];
    readFully(in, payload);
    for (int i = 0; i < payload.length; i++) {
      payload[i] ^= mask[i & 3];
    }
    return new Frame(fin, opcode, payload);
  }

  /**
   * One unmasked server frame with FIN set.
   *
   * @param opcode the opcode
   * @param payload the payload
   * @return the frame bytes
   */
  static byte[] frame(int opcode, byte[] payload) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(payload.length + 10);
    out.write(0x80 | opcode);
    int length = payload.length;
    if (length < 126) {
      out.write(length);
    } else if (length < 65536) {
      out.write(126);
      out.write(length >>> 8);
      out.write(length);
    } else {
      out.write(127);
      for (int shift = 56; shift >= 0; shift -= 8) {
        out.write((int) ((long) length >>> shift));
      }
    }
    out.write(payload, 0, length);
    return out.toByteArray();
  }

  /**
   * A text frame.
   *
   * @param text the message
   * @return the frame bytes
   */
  static byte[] text(String text) {
    return frame(TEXT, text.getBytes(StandardCharsets.UTF_8));
  }

  /**
   * A close frame with a status code.
   *
   * @param code the status code
   * @return the frame bytes
   */
  static byte[] close(int code) {
    return frame(CLOSE, new byte[] {(byte) (code >>> 8), (byte) code});
  }

  private static int readByte(InputStream in) throws IOException {
    int b = in.read();
    if (b < 0) {
      throw new EOFException("connection ended");
    }
    return b;
  }

  private static void readFully(InputStream in, byte[] into) throws IOException {
    int done = 0;
    while (done < into.length) {
      int n = in.read(into, done, into.length - done);
      if (n < 0) {
        throw new EOFException("connection ended");
      }
      done += n;
    }
  }
}
