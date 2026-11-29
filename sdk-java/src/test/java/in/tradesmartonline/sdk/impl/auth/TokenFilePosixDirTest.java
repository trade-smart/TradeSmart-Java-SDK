package in.tradesmartonline.sdk.impl.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import in.tradesmartonline.sdk.Secret;
import in.tradesmartonline.sdk.impl.log.CapturedLog;
import java.io.IOException;
import java.net.URI;
import java.nio.file.FileStore;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * The folder of a saved file on POSIX (docs/security.md): the SDK's own folder (the default
 * location's {@code tradesmart} folder, compared as a normalized absolute path) that this user owns
 * loses its group and other bits on the first save, with one INFO; any other folder open to group
 * or others is left unchanged, with one WARN per folder per JVM. Messages name the folder's last
 * segment only; a failure to read or change the mode is one WARN, and the file is still written.
 * Every folder here is a fresh temp folder, so the JVM-wide once-per-folder set is never raced. The
 * POSIX tests are disabled on Windows; the zip-file-system test runs everywhere.
 */
class TokenFilePosixDirTest {

  private static final OffsetDateTime ISSUED =
      OffsetDateTime.of(2026, 11, 10, 9, 15, 30, 0, ZoneOffset.ofHoursMinutes(5, 30));

  @TempDir Path dir;

  private static StoredLogin stored() {
    return new StoredLogin("SYNTH01", Secret.of("synthetic-token"), ISSUED, Expiry.next(ISSUED));
  }

  private static int mode(Path path) throws IOException {
    return (Integer) Files.getAttribute(path, "unix:mode") & 07777;
  }

  /** {@code parent/name} with the mode {@code mode} (octal, setgid and sticky included). */
  private Path folder(String parent, String name, int mode) throws IOException {
    assumeTrue(Files.getFileAttributeView(dir, PosixFileAttributeView.class) != null);
    Path folder = Files.createDirectories(dir.resolve(parent).resolve(name));
    Files.setAttribute(folder, "unix:mode", mode);
    assertThat(mode(folder)).isEqualTo(mode);
    return folder;
  }

  /** Saves {@code file}, with {@code sdkFolder} as the SDK's own (default) folder. */
  private static void save(Path file, String payload, CapturedLog log, @Nullable Path sdkFolder)
      throws IOException {
    TokenFile.writePrivate(file, payload, log.log(), TokenFile.UNIX_MODES, sdkFolder);
  }

  private static String info(String name) {
    return "restricted the folder '" + name + "' to its owner: group and others could access it";
  }

  private static String warning(String name) {
    return "group or others can access the folder '"
        + name
        + "': other users of this computer may be able to replace the saved files; restrict it"
        + " with chmod 700";
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  void existingTokenDirectoryIsTightenedOnPosix() throws IOException {
    Path folder = folder("config", "tradesmart", 0755);
    Path file = folder.resolve("token.json");
    CapturedLog captured = CapturedLog.create("tradesmart");

    // The default folder as the SDK resolves it: absolute, normalized, compared by path.
    save(file, "{}", captured, dir.resolve("config/../config/tradesmart"));

    assertThat(mode(folder)).isEqualTo(0700);
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        .isEqualTo("rw-------");
    assertThat(captured.messages("INFO")).containsExactly(info("tradesmart"));
    assertThat(captured.lines()).hasSize(1);
    assertThat(captured.lines()).noneMatch(line -> line.message().contains(dir.toString()));

    // The second save finds it private: nothing more is logged.
    save(file, "{}", captured, folder);
    assertThat(captured.lines()).hasSize(1);
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  void onlyTheGroupAndOtherBitsAreDroppedSetgidAndStickyStay() throws IOException {
    int[][] cases = {{0777, 0700}, {02775, 02700}, {01757, 01700}, {0701, 0700}, {0750, 0700}};
    for (int[] c : cases) {
      Path folder = folder("case" + Integer.toOctalString(c[0]), "tradesmart", c[0]);
      CapturedLog captured = CapturedLog.create("tradesmart");
      save(folder.resolve("credentials.json"), "{}", captured, folder);
      assertThat(mode(folder)).as(Integer.toOctalString(c[0])).isEqualTo(c[1]);
      assertThat(captured.messages("INFO")).as(Integer.toOctalString(c[0])).hasSize(1);
    }
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  void anotherFolderIsLeftUnchangedWithOneWarningPerJvm() throws IOException {
    Path sdkFolder = dir.resolve("default/tradesmart");
    // TRADESMART_TOKEN_FILE=~/token.json, or a folder shared on purpose with a group.
    Path home = folder("home", "someone", 0755);
    CapturedLog captured = CapturedLog.create("tradesmart");
    save(home.resolve("token.json"), "{}", captured, sdkFolder);
    assertThat(mode(home)).isEqualTo(0755);
    assertThat(Files.readString(home.resolve("token.json"))).isEqualTo("{}");
    assertThat(captured.messages("WARN")).containsExactly(warning("someone"));
    assertThat(captured.lines()).noneMatch(line -> line.message().contains(dir.toString()));

    // Once per folder per JVM: a second save (the keys file beside it) warns no more.
    save(home.resolve("credentials.json"), "{}", captured, sdkFolder);
    assertThat(captured.lines()).hasSize(1);

    Path shared = folder("srv", "conf", 02770);
    captured.clear();
    save(shared.resolve("token.json"), "{}", captured, sdkFolder);
    assertThat(mode(shared)).isEqualTo(02770);
    assertThat(captured.messages("WARN")).containsExactly(warning("conf"));
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  void aFolderNamedTradesmartThatIsNotTheDefaultIsLeftUnchanged() throws IOException {
    Path custom = folder("custom", "tradesmart", 0775);
    CapturedLog captured = CapturedLog.create("tradesmart");
    save(custom.resolve("token.json"), "{}", captured, dir.resolve("default/tradesmart"));
    assertThat(mode(custom)).isEqualTo(0775);
    assertThat(captured.messages("WARN")).containsExactly(warning("tradesmart"));
    assertThat(captured.messages("INFO")).isEmpty();

    // No default folder at all (the home folder cannot be found): nothing is changed either.
    Path other = folder("custom2", "tradesmart", 0775);
    captured.clear();
    save(other.resolve("token.json"), "{}", captured, null);
    assertThat(mode(other)).isEqualTo(0775);
    assertThat(captured.messages("WARN")).containsExactly(warning("tradesmart"));
  }

  /**
   * The default folder is a symbolic link (to a folder shared on purpose, say): its target is left
   * unchanged, with the WARN, because a mode change would follow the link.
   */
  @Test
  @DisabledOnOs(OS.WINDOWS)
  void aDefaultFolderThatIsASymbolicLinkIsLeftUnchangedWithOneWarning() throws IOException {
    Path target = folder("shared", "conf", 0755);
    Path link = Files.createDirectories(dir.resolve("linked")).resolve("tradesmart");
    Files.createSymbolicLink(link, target);
    CapturedLog captured = CapturedLog.create("tradesmart");
    save(link.resolve("token.json"), "{}", captured, link);
    assertThat(mode(target)).isEqualTo(0755);
    assertThat(Files.readString(target.resolve("token.json"))).isEqualTo("{}");
    assertThat(captured.messages("WARN")).containsExactly(warning("tradesmart"));
    assertThat(captured.messages("INFO")).isEmpty();
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  void thePublicWriteLeavesAFolderThatIsNotTheDefaultUnchanged() throws IOException {
    Path folder = folder("xdg", "tradesmart", 0775);
    TokenFile.write(folder.resolve("token.json"), stored());
    assertThat(mode(folder)).isEqualTo(0775);
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  void theDefaultFolderIgnoresTheOverrideAndIsAbsoluteAndNormalized() {
    Map<String, String> env = new HashMap<>();
    env.put("HOME", "/home/synth/../synth");
    env.put(TokenFile.ENV_VAR, "/elsewhere/token.json");
    assertThat(TokenFile.defaultFolder(env::get, Platform.POSIX))
        .isEqualTo(Path.of("/home/synth/.config/tradesmart"));
    env.put("XDG_CONFIG_HOME", "/xdg");
    assertThat(TokenFile.defaultFolder(env::get, Platform.POSIX))
        .isEqualTo(Path.of("/xdg/tradesmart"));
    assertThat(TokenFile.defaultFolder(name -> null, Platform.POSIX)).isNull();
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  void aPrivateFolderIsLeftAloneAndNothingIsLogged() throws IOException {
    for (String name : new String[] {"tradesmart", "private"}) {
      Path folder = folder("p-" + name, name, 0700);
      CapturedLog captured = CapturedLog.create("tradesmart");
      save(folder.resolve("token.json"), "{}", captured, folder);
      assertThat(mode(folder)).as(name).isEqualTo(0700);
      assertThat(captured.lines()).as(name).isEmpty();
    }
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  void theSdkFolderOwnedByAnotherUserIsLeftUnchangedWithOneWarning() throws IOException {
    Path folder = folder("other-owner", "tradesmart", 0777);
    try {
      Files.setAttribute(folder, "unix:uid", 4242); // needs root (the test containers run as root)
    } catch (IOException | UnsupportedOperationException | SecurityException e) {
      assumeTrue(false, "cannot change the owner here");
    }
    CapturedLog captured = CapturedLog.create("tradesmart");
    save(folder.resolve("token.json"), "{}", captured, folder);
    assertThat(mode(folder)).isEqualTo(0777);
    assertThat(captured.messages("WARN")).containsExactly(warning("tradesmart"));
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  void aFailureToReadOrChangeTheModeIsOneWarningAndTheFileIsStillWritten() throws IOException {
    Path folder = folder("broken", "tradesmart", 0755);
    TokenFile.FolderModes failing =
        new TokenFile.FolderModes() {
          @Override
          public int mode(Path path) throws IOException {
            throw new IOException("synthetic failure");
          }

          @Override
          public void setMode(Path path, int mode) throws IOException {
            throw new IOException("synthetic failure");
          }
        };
    CapturedLog captured = CapturedLog.create("tradesmart");
    TokenFile.writePrivate(
        folder.resolve("token.json"), "{\"a\":1}", captured.log(), failing, folder);
    assertThat(Files.readString(folder.resolve("token.json"))).isEqualTo("{\"a\":1}");
    assertThat(captured.messages("WARN"))
        .containsExactly(
            "could not check the permissions of the folder 'tradesmart' (IOException): other"
                + " users of this computer may be able to replace the saved files");
    assertThat(captured.lines()).noneMatch(line -> line.message().contains("synthetic"));

    // Reading works but changing fails: also one WARN.
    TokenFile.FolderModes readOnly =
        new TokenFile.FolderModes() {
          @Override
          public int mode(Path path) throws IOException {
            return TokenFile.UNIX_MODES.mode(path);
          }

          @Override
          public void setMode(Path path, int mode) throws IOException {
            throw new IOException("synthetic failure");
          }
        };
    captured.clear();
    TokenFile.writePrivate(folder.resolve("token.json"), "{}", captured.log(), readOnly, folder);
    assertThat(mode(folder)).isEqualTo(0755);
    assertThat(captured.messages("WARN")).hasSize(1);
    assertThat(captured.messages("INFO")).isEmpty();

    // A chmod that silently does nothing (some mounted file systems) warns, never claims success.
    TokenFile.FolderModes ignoring =
        new TokenFile.FolderModes() {
          @Override
          public int mode(Path path) throws IOException {
            return TokenFile.UNIX_MODES.mode(path);
          }

          @Override
          public void setMode(Path path, int mode) {}
        };
    captured.clear();
    TokenFile.writePrivate(folder.resolve("token.json"), "{}", captured.log(), ignoring, folder);
    assertThat(captured.messages("INFO")).isEmpty();
    assertThat(captured.messages("WARN"))
        .containsExactly(
            "could not restrict the folder 'tradesmart' to its owner: other users of this computer"
                + " may be able to replace the saved files");
  }

  /**
   * The drive cannot be looked up ({@code Files.getFileStore} throws, as "Mount point not found" in
   * some containers and sandboxes): the file mode still comes from the file system, so the file is
   * {@code rw-------}, the folder is still checked, and no "neither POSIX nor ACLs" WARN is given.
   */
  @Test
  @DisabledOnOs(OS.WINDOWS)
  void aDriveThatCannotBeLookedUpStillGetsAPrivateFile() throws IOException {
    Path folder = folder("no-store", "tradesmart", 0755);
    Path file = folder.resolve("token.json");
    TokenFile.FolderModes noStore =
        new TokenFile.FolderModes() {
          @Override
          public int mode(Path path) throws IOException {
            return TokenFile.UNIX_MODES.mode(path);
          }

          @Override
          public void setMode(Path path, int mode) throws IOException {
            TokenFile.UNIX_MODES.setMode(path, mode);
          }

          @Override
          public FileStore store(Path path) throws IOException {
            throw new IOException("Mount point not found");
          }
        };
    CapturedLog captured = CapturedLog.create("tradesmart");
    TokenFile.writePrivate(file, "{}", captured.log(), noStore, folder);
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        .isEqualTo("rw-------");
    assertThat(mode(folder)).isEqualTo(0700);
    assertThat(captured.messages("WARN")).isEmpty();
    assertThat(captured.messages("INFO")).containsExactly(info("tradesmart"));
  }

  /** Not POSIX-only: a zip file system has neither view, on every OS. */
  @Test
  void aFileSystemWithNeitherPosixNorAclGivesOneWarning() throws IOException {
    Path zip = dir.resolve("no-attributes.zip");
    try (FileSystem fs =
        FileSystems.newFileSystem(URI.create("jar:" + zip.toUri()), Map.of("create", "true"))) {
      Path file = fs.getPath("/tradesmart/token.json");
      CapturedLog captured = CapturedLog.create("tradesmart");
      TokenFile.writePrivate(file, "{}", captured.log());
      assertThat(Files.readString(file)).isEqualTo("{}");
      assertThat(captured.messages("WARN"))
          .containsExactly(
              "the file system of 'token.json' supports neither POSIX permissions nor ACLs:"
                  + " other users of this computer may be able to read it");
      assertThat(captured.lines()).hasSize(1);
    }
  }
}
