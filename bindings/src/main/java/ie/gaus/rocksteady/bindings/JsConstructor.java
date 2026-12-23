package ie.gaus.rocksteady.bindings;

import java.lang.annotation.*;

/// Permits scripts to make instances of a [JsType] class with `new` through this constructor. If a
/// class has no constructor with this annotation, only Java code can make its instances.
@Target(ElementType.CONSTRUCTOR)
@Retention(RetentionPolicy.SOURCE)
public @interface JsConstructor {}
