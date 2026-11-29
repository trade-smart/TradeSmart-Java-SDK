package in.tradesmartonline.sdk.params;

import in.tradesmartonline.sdk.TimeInput;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The options of {@code historicalData(exchange, token, params)} ({@code TPSeries},
 * sdk-behaviour.md §2.3): the window start and end and the candle interval in minutes. Each one
 * that is not set is not sent. Immutable and reusable.
 *
 * <pre>{@code
 * HistoricalDataParams.builder()
 *     .from(TimeInput.of(LocalDate.of(2026, 11, 10)))
 *     .to(TimeInput.of(OffsetDateTime.parse("2026-11-10T15:30:00+05:30")))
 *     .interval(5)
 *     .build()
 * }</pre>
 *
 * <p>{@link Builder#build()} does not validate: a time without an offset is refused by the call on
 * field {@code time}, an interval other than 1, 3, 5, 10, 15, 30, 60, 120 or 240 on field {@code
 * intrv}, and nothing is sent.
 *
 * @since 2.1.0
 */
public final class HistoricalDataParams {

  private final @Nullable TimeInput from;
  private final @Nullable TimeInput to;
  private final @Nullable String interval;

  private HistoricalDataParams(Builder builder) {
    this.from = builder.from;
    this.to = builder.to;
    this.interval = builder.interval;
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
   * The window start ({@code st}).
   *
   * @return the time, or {@code null} when not set
   */
  public @Nullable TimeInput from() {
    return from;
  }

  /**
   * The window end ({@code et}).
   *
   * @return the time, or {@code null} when not set
   */
  public @Nullable TimeInput to() {
    return to;
  }

  /**
   * The candle interval in minutes ({@code intrv}), as text.
   *
   * @return the interval, or {@code null} when not set
   */
  public @Nullable String interval() {
    return interval;
  }

  @Override
  public boolean equals(@Nullable Object other) {
    return other instanceof HistoricalDataParams p
        && Objects.equals(from, p.from)
        && Objects.equals(to, p.to)
        && Objects.equals(interval, p.interval);
  }

  @Override
  public int hashCode() {
    return Objects.hash(from, to, interval);
  }

  @Override
  public String toString() {
    return "HistoricalDataParams[from=" + from + ", to=" + to + ", interval=" + interval + "]";
  }

  /** Builds {@link HistoricalDataParams}. */
  public static final class Builder {

    private @Nullable TimeInput from;
    private @Nullable TimeInput to;
    private @Nullable String interval;

    private Builder() {}

    /**
     * Sets the window start.
     *
     * @param value the time, or {@code null} for none
     * @return this builder
     */
    public Builder from(@Nullable TimeInput value) {
      this.from = value;
      return this;
    }

    /**
     * Sets the window end.
     *
     * @param value the time, or {@code null} for none
     * @return this builder
     */
    public Builder to(@Nullable TimeInput value) {
      this.to = value;
      return this;
    }

    /**
     * Sets the candle interval in minutes.
     *
     * @param minutes 1, 3, 5, 10, 15, 30, 60, 120 or 240 (checked by the call)
     * @return this builder
     */
    public Builder interval(int minutes) {
      this.interval = Integer.toString(minutes);
      return this;
    }

    /**
     * Sets the candle interval in minutes as text, compared exactly ({@code "5"}).
     *
     * @param minutes the interval, or {@code null} for none
     * @return this builder
     */
    public Builder interval(@Nullable String minutes) {
      this.interval = minutes;
      return this;
    }

    /**
     * Builds the parameters; nothing is validated here.
     *
     * @return the parameters
     */
    public HistoricalDataParams build() {
      return new HistoricalDataParams(this);
    }
  }
}
