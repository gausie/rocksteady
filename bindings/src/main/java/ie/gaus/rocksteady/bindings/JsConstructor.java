package ie.gaus.rocksteady.bindings;

import java.lang.annotation.*;

/// Lets scripts create instances of a [JsType] class with `new`, using this constructor. Without
/// it, instances can only come from Java.
@Target(ElementType.CONSTRUCTOR)
@Retention(RetentionPolicy.SOURCE)
public @interface JsConstructor {}
