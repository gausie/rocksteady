package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.eq;
import static ie.gaus.rocksteady.Checks.eval;
import static ie.gaus.rocksteady.Checks.fails;

/** A literal may share its template, but each creation owns its mutations and prototype. */
final class LiteralChecks {
  static void run() {
    eq(
        true,
        eval(
            """
      function C() {}
      Object.defineProperty(C, "prototype", {writable:false});
      const d = Object.getOwnPropertyDescriptor(C, "prototype");
      new C() instanceof C && d.value.constructor === C && !d.writable && !d.configurable;
      """));
    eq(
        true,
        eval(
            """
      function D() {}
      Object.preventExtensions(D);
      Reflect.defineProperty(D, "prototype", {writable:false}) && new D() instanceof D;
      """));
    fails(
        "TypeError",
        () -> eval("Object.defineProperty(function(){}, 'prototype', {configurable:true})"));
    eq(
        true,
        eval(
            """
      const arrow = () => 1;
      Object.defineProperty(arrow, 'prototype', {writable:false});
      arrow.prototype === undefined;
      """));

    var script = Engine.compile("[{x:1,y:2,n:null},{x:3,y:4,n:null},1,true,null,'s',4,5];");
    for (int i = 0; i < 2; i++) {
      var r = new Realm();
      r.function("original", (context, ignored) -> r.run(script));
      eq(
          true,
          r.run(
              Engine.compile(
                  """
          const a=original(), b=original();
          if (a===b || a[0]===b[0]) throw 1;
          const o=a[0]; o.x=10; delete o.y; o[Symbol.iterator]=null;
          Object.defineProperty(a[1],"y",{get(){return this.x+7;}});
          a.length=2;
          b.length===8 && b[4]===null && b[5]==='s' && b[7]===5 &&
          o.n===null && a[1].y===10 && b[1].y===4 && b[0].x===1 && b[0].y===2 && b[0].n===null &&
            Object.hasOwn(b[1],"n") && Object.keys(o).join()==="x,n" && original()[1].x===3;
          """)));
    }
    eq("1,2,x", eval("Object.keys({x:1,2:2,1:3}).join();"));
    eq(true, eval("let a=[1,,3,4,5,6,7,8];a.length===8 && !(1 in a);"));
    eq(9d, eval("let a=[1,2,3,...[4,5],6,7,8,9];a[8];"));
    eq(8d, eval("let n=7;[1,2,3,4,5,6,7,++n][7];"));
    eq(
        true,
        eval(
            """
        const xs=[1,2,3,4,5,6,7,8];
        const before=xs[1]===2 && xs[1.5]===undefined && xs[-1]===undefined &&
          !("01" in xs) && ("0" in xs) && xs[0]===1 && xs[8]===undefined;
        Object.defineProperty(xs, "1", {get() {return 19;}});
        delete xs[4]; xs[9]=10;
        before && xs.length===10 && xs[1]===19 && !("4" in xs) && xs[9]===10;
        """));
    eq("0,1,2,3,4,5,6,7,length", eval("Reflect.ownKeys([1,2,3,4,5,6,7,8]).join();"));
    eq(true, eval("let xs=[1,2,3,4,5,6,7,8]; Object.freeze(xs); Object.isFrozen(xs);"));
    eq("1,2,3,4,5,6,7,8,9", eval("let xs=[1,2,3,4,5,6,7,8]; xs.push(9); xs.join();"));
    fails(
        "Cancelled",
        () -> Realm.builder().budget(16).build().run(Engine.compile("[1,2,3,4,5,6,7,8];")));
    eq(true, eval("let o={x:null};'x' in o && o.x===null && !('y' in o);"));
    eq("3,4", eval("let o={a:1,b:4,a:3};Object.values(o).join();"));
    eq(6d, eval("let a=0;let b={x:++a,y:++a,z:++a};b.x+b.y+b.z;"));
    eq(true, eval("let x={__proto__:null,v:1};Object.getPrototypeOf(x)===null;"));
    eq(true, eval("let x={v:1};Object.freeze(x);Object.isFrozen(x);"));
    eq(true, eval("let x={v:1};let y=new Proxy(x,{});y.v=3; x.v===3;"));
    eq(9d, eval("let o={x:1};Object.defineProperty(o,'x',{value:9});o.x;"));
    eq(true, eval("let a={x:1};let b={...a};delete a.x;b.x===1&&!('x' in a);"));
    eq(true, eval("let a={x:1};Object.setPrototypeOf(a,{y:2});a.y===2&&a.x===1;"));
    fails("TypeError", () -> eval("'use strict';let o={v:1};Object.freeze(o);o.v=3;"));
    eq(1d, eval("let o={v:1};Object.freeze(o);o.v=3;o.v;"));
    fails(
        "Cancelled",
        () -> Realm.builder().budget(6).build().run(Engine.compile("({a:1,b:2,c:3});")));
  }
}
