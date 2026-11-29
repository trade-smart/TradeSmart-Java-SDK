package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.impl.auth.Platform;
import in.tradesmartonline.sdk.impl.instruments.CacheFolder;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * Where the script master is saved (sdk-behaviour.md §8.1): {@code destDir}, else {@code
 * instruments_dir}, else the user cache folder ({@code $XDG_CACHE_HOME/tradesmart}, fallback {@code
 * ~/.cache/tradesmart}; {@code %LOCALAPPDATA%\tradesmart\Cache} on Windows); a leading {@code ~} is
 * expanded. Paths are compared with {@code /} separators so the Windows rules run on any machine.
 */
class CacheFolderTest {

  private static Function<String, @Nullable String> env(Map<String, String> values) {
    return values::get;
  }

  private static String slashes(Path path) {
    return path.toString().replace('\\', '/');
  }

  @Test
  void posixUsesXdgCacheHome() {
    Path folder =
        CacheFolder.resolve(
            env(Map.of("XDG_CACHE_HOME", "/x/cache", "HOME", "/h")), Platform.POSIX);
    assertThat(slashes(folder)).isEqualTo("/x/cache/tradesmart");
  }

  @Test
  void posixFallsBackToHomeDotCache() {
    assertThat(slashes(CacheFolder.resolve(env(Map.of("HOME", "/h")), Platform.POSIX)))
        .isEqualTo("/h/.cache/tradesmart");
  }

  @Test
  void posixIgnoresARelativeOrBlankXdgCacheHome() {
    assertThat(
            slashes(
                CacheFolder.resolve(
                    env(Map.of("XDG_CACHE_HOME", "rel/cache", "HOME", "/h")), Platform.POSIX)))
        .isEqualTo("/h/.cache/tradesmart");
    assertThat(
            slashes(
                CacheFolder.resolve(
                    env(Map.of("XDG_CACHE_HOME", "  ", "HOME", "/h")), Platform.POSIX)))
        .isEqualTo("/h/.cache/tradesmart");
  }

  @Test
  void windowsUsesLocalAppData() {
    Path folder =
        CacheFolder.resolve(
            env(Map.of("LOCALAPPDATA", "/C/Users/u/AppData/Local", "USERPROFILE", "/C/Users/u")),
            Platform.WINDOWS);
    assertThat(slashes(folder)).isEqualTo("/C/Users/u/AppData/Local/tradesmart/Cache");
  }

  @Test
  void windowsFallsBackToTheProfile() {
    Path folder = CacheFolder.resolve(env(Map.of("USERPROFILE", "/C/Users/u")), Platform.WINDOWS);
    assertThat(slashes(folder)).isEqualTo("/C/Users/u/AppData/Local/tradesmart/Cache");
  }

  @Test
  void noHomeIsAConfigurationError() {
    assertThatThrownBy(() -> CacheFolder.resolve(env(Map.of()), Platform.POSIX))
        .isInstanceOf(ConfigurationException.class)
        .hasMessageContaining("HOME")
        .hasMessageContaining("instruments_dir");
  }

  @Test
  void destDirWinsAndATildeIsExpanded() {
    ClientConfig config = ClientConfig.builder().instrumentsDir("/configured").build();
    Function<String, @Nullable String> e = env(Map.of("HOME", "/h"));
    assertThat(slashes(CacheFolder.target("NSE", "~/sm", config, e, Platform.POSIX)))
        .isEqualTo("/h/sm/NSE_symbols.txt");
    assertThat(slashes(CacheFolder.target("NSE", "~", config, e, Platform.POSIX)))
        .isEqualTo("/h/NSE_symbols.txt");
    assertThat(slashes(CacheFolder.target("NFO", "/given", config, e, Platform.POSIX)))
        .isEqualTo("/given/NFO_symbols.txt");
  }

  @Test
  void instrumentsDirIsNextAndATildeIsExpanded() {
    Function<String, @Nullable String> e = env(Map.of("HOME", "/h"));
    ClientConfig configured = ClientConfig.builder().instrumentsDir("~/cfg").build();
    assertThat(slashes(CacheFolder.target("NSE", null, configured, e, Platform.POSIX)))
        .isEqualTo("/h/cfg/NSE_symbols.txt");
  }

  @Test
  void theCacheFolderIsLast() {
    Function<String, @Nullable String> e = env(Map.of("HOME", "/h"));
    assertThat(slashes(CacheFolder.target("MCX", null, ClientConfig.defaults(), e, Platform.POSIX)))
        .isEqualTo("/h/.cache/tradesmart/MCX_symbols.txt");
  }

  @Test
  void aTildeInsideTheNameIsKept() {
    Function<String, @Nullable String> e = env(Map.of("HOME", "/h"));
    assertThat(
            slashes(CacheFolder.target("NSE", "/a/~b", ClientConfig.defaults(), e, Platform.POSIX)))
        .isEqualTo("/a/~b/NSE_symbols.txt");
  }
}
