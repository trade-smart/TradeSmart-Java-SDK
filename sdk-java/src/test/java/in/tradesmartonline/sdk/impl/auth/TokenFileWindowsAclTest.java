package in.tradesmartonline.sdk.impl.auth;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.Secret;
import in.tradesmartonline.sdk.impl.log.CapturedLog;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.UserPrincipal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * On Windows (NTFS) the token and keys files get an ACL granting full control to this process's
 * user (and to the file's owner when it differs), and no inherited entries (docs/security.md).
 * Skipped elsewhere; must run on Windows (CI or by hand) before the first Java release.
 */
@EnabledOnOs(OS.WINDOWS)
class TokenFileWindowsAclTest {

  private static final OffsetDateTime ISSUED =
      OffsetDateTime.of(2026, 11, 10, 9, 15, 30, 0, ZoneOffset.ofHoursMinutes(5, 30));

  @TempDir Path dir;

  /**
   * The ACL grants full control to this process's user and, when it differs (an elevated process
   * can have {@code BUILTIN\Administrators} as the owner), to the file's owner; nothing else, and
   * nothing inherited from the folder.
   */
  private static void assertOwnerOnly(Path file) throws IOException {
    AclFileAttributeView view = Files.getFileAttributeView(file, AclFileAttributeView.class);
    assertThat(view).as("NTFS ACL view").isNotNull();
    UserPrincipal user =
        file.getFileSystem()
            .getUserPrincipalLookupService()
            .lookupPrincipalByName(System.getProperty("user.name"));
    Set<UserPrincipal> expected = new HashSet<>(List.of(user, view.getOwner()));
    List<AclEntry> acl = view.getAcl();
    assertThat(acl)
        .as("only the user and the owner, nothing inherited from %s", file.getParent())
        .hasSize(expected.size());
    Set<UserPrincipal> granted = new HashSet<>();
    for (AclEntry entry : acl) {
      assertThat(entry.type()).isEqualTo(AclEntryType.ALLOW);
      assertThat(entry.permissions()).isEqualTo(EnumSet.allOf(AclEntryPermission.class));
      assertThat(entry.flags()).isEmpty();
      granted.add(entry.principal());
    }
    assertThat(granted).isEqualTo(expected);
  }

  @Test
  void windowsTokenFileGetsOwnerOnlyAcl() throws IOException {
    Path file = dir.resolve("tradesmart").resolve("token.json");
    CapturedLog captured = CapturedLog.create("tradesmart");
    StoredLogin login =
        new StoredLogin("SYNTH01", Secret.of("synthetic-token"), ISSUED, Expiry.next(ISSUED));
    TokenFile.write(file, login);
    assertOwnerOnly(file);
    // A replaced file gets the same ACL (the temp file's, moved over the target).
    TokenFile.writePrivate(file, "{}", captured.log());
    assertOwnerOnly(file);
    assertThat(captured.lines()).isEmpty();
  }

  @Test
  void theSavedKeysFileGetsOwnerOnlyAclToo() throws IOException {
    Path file = dir.resolve(KeyFile.FILE_NAME);
    KeyFile.save(file, "SYNTH01", "synthetic-app-key", "synthetic-secret-key");
    assertOwnerOnly(file);
  }
}
