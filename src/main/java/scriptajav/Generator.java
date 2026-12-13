package scriptajav;

import java.util.*;

final class Generator extends JsObject {
  Frame suspended;
  ArrayDeque<Runnable> requests;
  boolean draining, busy;
  boolean running, started, async;

  Generator(Realm owner, Frame frame) {
    super(owner, frame.code.async() ? owner.generatorPrototype : owner.syncGeneratorPrototype);
    suspended = frame;
    async = frame.code.async();
  }
}
