package ie.gaus.rocksteady.internal.objects;

public record PropertyAttributes(boolean writable, boolean enumerable, boolean configurable) {
  public static final PropertyAttributes DEFAULT = new PropertyAttributes(true, true, true);
  public static final PropertyAttributes METHOD = new PropertyAttributes(true, false, true);
  public static final PropertyAttributes INFO = new PropertyAttributes(false, false, true);
  public static final PropertyAttributes FIXED = new PropertyAttributes(false, false, false);
  public static final PropertyAttributes LENGTH = new PropertyAttributes(true, false, false);
}
