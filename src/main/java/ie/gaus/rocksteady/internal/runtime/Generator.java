package ie.gaus.rocksteady.internal.runtime;

import ie.gaus.rocksteady.internal.objects.JsObject;
import java.util.*;

public final class Generator extends JsObject {
  public Frame suspended;
  public ArrayDeque<Runnable> requests;
  public boolean draining, busy;
  public boolean running, started, async;

  public Generator(RuntimeRealm owner, Frame frame) {
    super(owner, frame.code.async() ? owner.generatorPrototype : owner.syncGeneratorPrototype);
    suspended = frame;
    async = frame.code.async();
  }
}
