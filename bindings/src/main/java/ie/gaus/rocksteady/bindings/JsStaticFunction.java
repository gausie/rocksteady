package ie.gaus.rocksteady.bindings;

import java.lang.annotation.*;

/** Exports a static method on a module or native constructor. */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.SOURCE)
public @interface JsStaticFunction {
  /** Defaults to the Java name. */
  String value() default "";
}
