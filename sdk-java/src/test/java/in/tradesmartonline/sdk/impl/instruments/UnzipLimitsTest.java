package in.tradesmartonline.sdk.impl.instruments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.errors.ResponseParseException;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.impl.auth.Platform;
import in.tradesmartonline.sdk.impl.log.CapturedLog;
import in.tradesmartonline.sdk.support.InMemoryTransport;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The inflate cap of the script-master zip member (sdk-behaviour.md §8.1): a member that inflates
 * past the cap ({@link Unzip#MAX_INFLATED_BYTES}, tested with a small one) is refused while it is
 * read (a zip bomb never fills the heap or the disk), nothing is saved and the temp file is
 * removed.
 */
@Timeout(60)
class UnzipLimitsTest {

  private static final Instant NOW = Instant.parse("2026-11-10T04:30:00Z");
  private static final Map<String, List<String>> LAST_MODIFIED =
      Map.of("Last-Modified", List.of("Tue, 10 Nov 2026 01:30:00 GMT"));

  /** The cap of the bomb tests: 1 MiB. */
  private static final long SMALL_CAP = 1L << 20;

  @TempDir Path dir;

  private final InMemoryTransport transport = new InMemoryTransport();
  private final CapturedLog log = CapturedLog.create("tradesmart.instruments");

  private ScriptMaster scriptMaster() {
    return new ScriptMaster(
        ClientConfig.builder().instrumentsDir(dir.toString()).build(),
        () -> ScriptMaster.unclosed(transport),
        Clock.fixed(NOW, ZoneOffset.UTC),
        log.log(),
        name -> null,
        Platform.POSIX,
        () -> {});
  }

  /** A zip whose one member {@code name} holds {@code size} zero bytes (deflated: ~1000:1). */
  private static byte[] zeros(String name, long size) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(out)) {
      zip.setLevel(Deflater.BEST_SPEED);
      zip.putNextEntry(new ZipEntry(name));
      byte[] chunk = new byte[1 << 16];
      for (long left = size; left > 0; left -= chunk.length) {
        zip.write(chunk, 0, (int) Math.min(chunk.length, left));
      }
      zip.closeEntry();
    }
    return out.toByteArray();
  }

  private List<Path> filesInDir() throws IOException {
    try (Stream<Path> files = Files.list(dir)) {
      return files.toList();
    }
  }

  @Test
  void theCapIs512MiB() {
    assertThat(Unzip.MAX_INFLATED_BYTES).isEqualTo(512L * 1024 * 1024);
  }

  @Test
  void zipBombIsRefused() throws Exception {
    // A small cap on a crafted member: the production cap ({@link #theCapIs512MiB}) would write
    // 512 MiB in the gate. The same pair as a download: unzipped into the atomic temp file.
    byte[] bomb = zeros("NSE_symbols.txt", SMALL_CAP + 1);
    assertThat(bomb.length).isLessThan(64 << 10); // a small download
    Path target = dir.resolve("NSE_symbols.txt");

    assertThatThrownBy(() -> unzipTo(target, bomb))
        .isInstanceOf(TradeSmartException.class)
        .isInstanceOfSatisfying(
            ResponseParseException.class,
            e -> {
              assertThat(e.getMessage())
                  .contains("larger than")
                  .contains(String.valueOf(SMALL_CAP));
              assertThat(e.httpStatus()).isEqualTo(200);
              assertThat(e.endpoint()).isEqualTo("script_master");
            });
    // Nothing saved, and the temp file is gone.
    assertThat(filesInDir()).isEmpty();
  }

  /**
   * Skipped members are inflated too (to reach the next one): their bytes count against the same
   * cap, so a bomb in a member that is never saved costs no more than the cap's worth of CPU.
   */
  @Test
  void bytesInflatedForSkippedMembersCountAgainstTheCap() throws Exception {
    ByteArrayOutputStream zipped = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(zipped)) {
      zip.setLevel(Deflater.BEST_SPEED);
      zip.putNextEntry(new ZipEntry("padding.bin")); // not .txt: skipped
      byte[] chunk = new byte[1 << 16];
      for (long left = SMALL_CAP + 1; left > 0; left -= chunk.length) {
        zip.write(chunk, 0, (int) Math.min(chunk.length, left));
      }
      zip.closeEntry();
      zip.putNextEntry(new ZipEntry("NSE_symbols.txt"));
      zip.write("Exchange,Token\nNSE,22\n".getBytes(StandardCharsets.UTF_8));
      zip.closeEntry();
    }
    Path target = dir.resolve("NSE_symbols.txt");

    assertThatThrownBy(() -> unzipTo(target, zipped.toByteArray()))
        .isInstanceOfSatisfying(
            ResponseParseException.class,
            e ->
                assertThat(e.getMessage())
                    .contains("larger than")
                    .contains(String.valueOf(SMALL_CAP)));
    assertThat(filesInDir()).isEmpty();
  }

  @Test
  void aSkippedMemberAndTheSavedOneMayTogetherReachTheCap() throws Exception {
    long half = SMALL_CAP / 2;
    ByteArrayOutputStream zipped = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(zipped)) {
      zip.putNextEntry(new ZipEntry("padding.bin"));
      zip.write(new byte[(int) half]);
      zip.closeEntry();
      zip.putNextEntry(new ZipEntry("NSE_symbols.txt"));
      zip.write(new byte[(int) (SMALL_CAP - half)]);
      zip.closeEntry();
    }
    Path target = dir.resolve("NSE_symbols.txt");
    unzipTo(target, zipped.toByteArray());
    assertThat(Files.size(target)).isEqualTo(SMALL_CAP - half);
  }

  @Test
  void aMemberOfExactlyTheCapIsSaved() throws Exception {
    Path target = dir.resolve("NSE_symbols.txt");
    unzipTo(target, zeros("NSE_symbols.txt", SMALL_CAP));
    assertThat(Files.size(target)).isEqualTo(SMALL_CAP);
    assertThat(filesInDir()).containsExactly(target);
  }

  /** What a download does with the zip, with the small cap. */
  private static void unzipTo(Path target, byte[] zip) throws IOException {
    Freshness.writeAtomic(
        target,
        temp -> Unzip.extractTextMember(zip, "NSE", () -> Files.newOutputStream(temp), SMALL_CAP));
  }

  @Test
  void aLaterExchangeMemberReplacesTheFirstTextMemberAlreadyWritten() throws Exception {
    // The first .txt member is streamed out before the exchange's own member is seen.
    ByteArrayOutputStream zipped = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(zipped)) {
      zip.putNextEntry(new ZipEntry("readme.txt"));
      zip.write("a much longer first text member\n".repeat(10).getBytes(StandardCharsets.UTF_8));
      zip.closeEntry();
      zip.putNextEntry(new ZipEntry("NSE_symbols.txt"));
      zip.write("Exchange,Token\nNSE,22\n".getBytes(StandardCharsets.UTF_8));
      zip.closeEntry();
    }
    transport.reply(InMemoryTransport.binary(200, zipped.toByteArray(), LAST_MODIFIED));

    Path file = scriptMaster().download("NSE", null, false);

    assertThat(Files.readString(file)).isEqualTo("Exchange,Token\nNSE,22\n");
    assertThat(filesInDir())
        .extracting(p -> p.getFileName().toString())
        .containsExactlyInAnyOrder("NSE_symbols.txt", "NSE_symbols.txt.checked");
  }

  @Test
  void aSinkThatFailsIsAnIoErrorNotAParseError() throws Exception {
    byte[] zip = zeros("NSE_symbols.txt", 10);
    assertThatThrownBy(
            () ->
                Unzip.extractTextMember(
                    zip,
                    "NSE",
                    () ->
                        new OutputStream() {
                          @Override
                          public void write(int b) throws IOException {
                            throw new IOException("disk full");
                          }
                        }))
        .isInstanceOf(IOException.class)
        .hasMessage("disk full");
  }
}
