package ie.gaus.rocksteady.bindings;

import java.lang.annotation.*;

/** Generates a NativeType registration. Only annotated members are exposed. */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.SOURCE)
public @interface JsType {
  /** Defaults to the Java name. */
  String value() default "";
}
