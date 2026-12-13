package scriptajav.internal.runtime;

import static scriptajav.Engine.UNDEFINED;
import static scriptajav.internal.runtime.Values.arg;
import static scriptajav.internal.runtime.Values.string;

import java.util.*;
import scriptajav.HostFunction;
import scriptajav.internal.objects.JsObject;
import scriptajav.internal.objects.PropertyAttributes;

public final class Errors {
  public static final class ErrorValue extends JsObject {
    final String kind;

    public String stack;

    void capture(Frame frame) {
      StringBuilder text = new StringBuilder(kind);
      if (properties.get("message") instanceof String message && !message.isEmpty())
        text.append(": ").append(message);
      for (int depth = 0; frame != null && depth < 32; frame = frame.caller, depth++) {
        Object name = frame.callee == null ? "<script>" : frame.callee.properties.get("name");
        text.append("\n    at ")
            .append(name instanceof String id && !id.isEmpty() ? id : "<anonymous>");
        if (frame.code.span() != null)
          text.append(" (offset ").append(frame.code.span().start()).append(')');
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
      return e;
    }
  }
}
