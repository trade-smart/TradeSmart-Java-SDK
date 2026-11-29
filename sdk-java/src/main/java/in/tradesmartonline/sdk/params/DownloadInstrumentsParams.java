package in.tradesmartonline.sdk.params;

import java.nio.file.Path;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The options of {@code downloadInstruments(exchange, params)} (sdk-behaviour.md §2.3, §8.1, §8.2):
 * the folder to save {@code <EXCH>_symbols.txt} in and whether to download even when the saved file
 * is fresh. Immutable and reusable.
 *
 * <pre>{@code
 * Path file = client.downloadInstruments("NFO",
 *     DownloadInstrumentsParams.builder().destDir("~/data").force(true).build());
 * }</pre>
 *
 * @since 2.1.0
 */
public final class DownloadInstrumentsParams {

  private final @Nullable String destDir;
  private final boolean force;

  private DownloadInstrumentsParams(Builder builder) {
    this.destDir = builder.destDir;
    this.force = builder.force;
  }

  /**
   * A new builder.
   *
   * @return the builder
   */
  public static Builder builder() {
    return new Builder();
  }

  /**
   * The folder to save the file in.
   *
   * @return the folder as given (a leading {@code ~} is expanded by the call), or {@code null} for
   *     the configured {@code instruments_dir}, else the user cache folder
   */
  public @Nullable String destDir() {
    return destDir;
  }

  /**
   * Whether to download even when the saved file is fresh.
   *
   * @return {@code false} unless set
   */
  public boolean force() {
    return force;
  }

  @Override
  public boolean equals(@Nullable Object other) {
    return other instanceof DownloadInstrumentsParams p
        && Objects.equals(destDir, p.destDir)
        && force == p.force;
  }

  @Override
  public int hashCode() {
    return Objects.hash(destDir, force);
  }

  @Override
  public String toString() {
    return "DownloadInstrumentsParams[destDir=" + destDir + ", force=" + force + "]";
  }

  /** Builds {@link DownloadInstrumentsParams}. */
  public static final class Builder {

    private @Nullable String destDir;
    private boolean force;

    private Builder() {}

    /**
     * Sets the folder; a leading {@code ~} means the home folder.
     *
     * @param value the folder, or {@code null} for the default
     * @return this builder
     */
    public Builder destDir(@Nullable String value) {
      this.destDir = value;
      return this;
    }

    /**
     * Sets the folder.
     *
     * @param value the folder, or {@code null} for the default
     * @return this builder
     */
    public Builder destDir(@Nullable Path value) {
      this.destDir = value == null ? null : value.toString();
      return this;
    }

    /**
     * Downloads even when the saved file is fresh.
     *
     * @param value whether to force the download
     * @return this builder
     */
    public Builder force(boolean value) {
      this.force = value;
      return this;
    }

    /**
     * Builds the parameters; nothing is validated here.
     *
     * @return the parameters
     */
    public DownloadInstrumentsParams build() {
      return new DownloadInstrumentsParams(this);
    }
  }
}
