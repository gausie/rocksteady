package ie.gaus.rocksteady.bindings;

import java.lang.annotation.*;

/**
 * Exports a getter. A void setter with the same visible name and type makes the property writable.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.SOURCE)
public @interface JsProperty {
  /** Defaults to the Java name. */
  String value() default "";
}
