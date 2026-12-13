package scriptajav;


record PropertyAttributes(boolean writable, boolean enumerable, boolean configurable) {
  static final PropertyAttributes DEFAULT = new PropertyAttributes(true, true, true);
  static final PropertyAttributes METHOD = new PropertyAttributes(true, false, true);
  static final PropertyAttributes INFO = new PropertyAttributes(false, false, true);
  static final PropertyAttributes FIXED = new PropertyAttributes(false, false, false);
  static final PropertyAttributes LENGTH = new PropertyAttributes(true, false, false);
}
