package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.string;

import ie.gaus.rocksteady.JsFrame;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import java.util.*;

public final class Errors {
  public static final class ErrorValue extends JsObject {
    final String kind;

    public String stack;
    List<JsFrame> frames = List.of();

    // Diagnostics must work even if guest code has replaced every Error property with a getter.
    String message() {
      return Values.flat(properties.get("message")) instanceof String text ? text : "";
    }

    public String diagnostic() {
      return heading().toString();
    }

    private StringBuilder heading() {
      StringBuilder text = new StringBuilder(kind);
      String message = message();
      if (!message.isEmpty()) text.append(": ").append(message);
      return text;
    }

    void capture(List<JsFrame> trace) {
      frames = trace;
      var text = heading();
      for (var frame : trace) text.append("\n    at ").append(frame);
      stack = text.toString();
    }

    void capture(Activation frame) {
      var text = heading();
      for (int depth = 0;
          frame != null && depth < Limits.STACK_FRAMES;
          frame = frame.caller, depth++) {
        Object name = frame.callee == null ? "<script>" : frame.callee.properties.get("name");
        text.append("\n    at ")
            .append(Values.flat(name) instanceof String id && !id.isEmpty() ? id : "<anonymous>");
        var span = frame.body().span();
        if (span != null) text.append(" (offset ").append(span.start()).append(')');
      }
      stack = text.toString();
    }

    public ErrorValue(RuntimeRealm realm, JsObject proto, String kind) {
      super(realm, proto);
      this.kind = kind;
      stack = kind;
    }

    public void detail(String name, Object value) {
      properties.put(name, value);
      setAttributes(name, PropertyAttributes.METHOD);
    }
  }

  public static final class ErrorConstructor extends JsObject implements HostFunction {
    public final String kind;
    public final JsObject proto;

    public ErrorConstructor(RuntimeRealm realm, String name, ErrorConstructor base) {
      super(realm, base == null ? realm.functionPrototype : base);
      kind = name;
      properties.put("length", name.equals("SuppressedError") ? 3d : 1d);
      properties.put("name", name);
      proto = new JsObject(realm, base == null ? realm.objectPrototype : base.proto);
      properties.put("prototype", proto);
      proto.properties.put("constructor", this);
      proto.properties.put("name", name);
      proto.properties.put("message", "");
      for (String k : List.of("constructor", "name", "message"))
        proto.setAttributes(k, PropertyAttributes.METHOD);
    }

    public Object invoke(Object... args) {
      ErrorValue e = new ErrorValue(owner, proto, kind);
      boolean suppressed = kind.equals("SuppressedError");
      Object message = arg(args, suppressed ? 2 : 0);
      if (message != UNDEFINED) e.detail("message", string(message));
      if (suppressed) {
        e.detail("error", arg(args, 0));
        e.detail("suppressed", arg(args, 1));
      } else if (arg(args, 1) instanceof JsObject opts && opts.has("cause"))
        e.detail("cause", owner.read(opts, "cause"));
      if (owner.trace != null) e.capture(owner.stackTrace());
      return e;
    }
  }
}
