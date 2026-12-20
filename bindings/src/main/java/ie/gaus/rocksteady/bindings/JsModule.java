package ie.gaus.rocksteady.bindings;

import java.lang.annotation.*;

/** Exports the annotated members and nested JS types of a host as a native module. */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.SOURCE)
public @interface JsModule {
  /** Defaults to the Java name. */
  String value() default "";

  /** Other types to export alongside directly nested @JsType declarations. */
  Class<?>[] types() default {};
}
