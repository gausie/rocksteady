package embedding;

import ie.gaus.rocksteady.nativeapi.NativeObject;
import ie.gaus.rocksteady.nativeapi.NativeType;

/** Same JS surface and numeric operations as MyNativeDate, with the optional weak link. */
final class LinkedDate extends NativeObject {
  static final NativeType<LinkedDate> TYPE =
      NativeType.<LinkedDate>builder("MyNativeDate")
          .constructor(1, (ctx, args) -> new LinkedDate(args.getDouble(0)))
          .method("getTime", 0, (date, ctx, args) -> date.time)
          .method("setTime", 1, (date, ctx, args) -> date.setTime(args.getDouble(0)))
          .build();

  private double time;

  LinkedDate(double millis) {
    setTime(millis);
  }

  private double setTime(double millis) {
    return time = Math.abs(millis) <= 8.64e15 ? (double) (long) millis : Double.NaN;
  }
}
