package ie.gaus.rocksteady.bindings;

import java.lang.annotation.*;

/** Explicitly enables guest construction of a native type through this constructor. */
@Target(ElementType.CONSTRUCTOR)
@Retention(RetentionPolicy.SOURCE)
public @interface JsConstructor {}
