package in.tradesmartonline.sdk.impl.types;

import java.util.HashSet;
import java.util.Set;

/**
 * The unrecognised date-time shapes already reported: each shape once, at most {@value #MAX_SHAPES}
 * shapes, so a feed of ever-new shapes cannot grow memory or logs (§7.1).
 */
public final class UnknownShapes {

  /** The most shapes ever reported by one registry. */
  public static final int MAX_SHAPES = 50;

  /** The registry the field types use (one per JVM, as Python's module-level set). */
  public static final UnknownShapes DEFAULT = new UnknownShapes();

  private final Set<String> reported = new HashSet<>();

  /** Creates an empty registry. */
  public UnknownShapes() {}

  /**
   * Records {@code shape}; {@code true} when it should be reported now (not seen before and the
   * registry is not full).
   */
  public synchronized boolean firstReport(String shape) {
    if (reported.size() >= MAX_SHAPES) {
      return false;
    }
    return reported.add(shape);
  }

  /** The number of shapes recorded. */
  public synchronized int size() {
    return reported.size();
  }
}
