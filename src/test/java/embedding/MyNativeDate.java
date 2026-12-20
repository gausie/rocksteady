package embedding;

import ie.gaus.rocksteady.nativeapi.NativeType;

/** Public API fixture covering the numeric millisecond operations used in the Date probes. */
final class MyNativeDate {
  static final NativeType<MyNativeDate> TYPE =
      NativeType.<MyNativeDate>builder("MyNativeDate")
          .constructor(1, (ctx, args) -> new MyNativeDate(args.getDouble(0)))
          .method("getTime", 0, (date, ctx, args) -> date.time)
          .method("setTime", 1, (date, ctx, args) -> date.setTime(args.getDouble(0)))
          .build();

  private double time;

  MyNativeDate(double millis) {
    setTime(millis);
  }

  private double setTime(double millis) {
    return time = Math.abs(millis) <= 8.64e15 ? (double) (long) millis : Double.NaN;
  }
}
