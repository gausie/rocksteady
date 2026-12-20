package ie.gaus.rocksteady.bindings;

import java.lang.annotation.*;

/**
 * Exports an instance method of a module or native type. Overloads must have distinct JS arities.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.SOURCE)
public @interface JsFunction {
  /** Defaults to the Java name. */
  String value() default "";
}
