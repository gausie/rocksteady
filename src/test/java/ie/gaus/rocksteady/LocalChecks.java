package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.eq;
import static ie.gaus.rocksteady.Checks.eval;
import static ie.gaus.rocksteady.Checks.fails;

/** Compare lexical lifetimes at block entries, loop backedges and abrupt exits. */
final class LocalChecks {
  static void run() {
    // The initializer, test, update and body can each retain a different iteration.
    eq(
        "0",
        eval(
            """
          let saved;
          for (let i=0, read=()=>i; i<3; i++) saved=read;
          String(saved());
          """));
    eq(
        "0123:123",
        eval(
            """
          const tests=[], updates=[];
          for (let i=0; (tests.push(()=>i), i<3); (updates.push(()=>i), i++)) {}
          tests.map(f=>f()).join("") + ":" + updates.map(f=>f()).join("");
          """));
    eq(
        "012",
        eval(
            """
          const callbacks=[];
          for (let i=0; i<3; ++i) {
            function read() { return i; }
            callbacks.push(read);
          }
          callbacks.map(f=>f()).join("");
          """));
    eq(
        "012",
        eval(
            """
          const callbacks=[];
          for (let i=0; i<3; ++i) callbacks.push(eval("()=>i"));
          callbacks.map(f=>f()).join("");
          """));
    eq(
        "012",
        eval(
            """
          const constructors=[];
          for (let i=0; i<3; ++i) constructors.push(class { get value() { return i; } });
          constructors.map(C=>new C().value).join("");
          """));
    eq(
        "00,01,10,11",
        eval(
            """
          let output="";
          outer: for (let i=0; i<2; ++i) {
            for (let j=0; j<4; ++j) {
              if (j===2) continue outer;
              output += (output ? "," : "") + i + j;
            }
          }
          output;
          """));
    eq(
        "00,01,10,11",
        eval(
            """
          const callbacks=[];
          for (let i=0; i<2; ++i) {
            for (let j=0; j<2; ++j) callbacks.push(()=>"" + i + j);
          }
          callbacks.map(f=>f()).join(",");
          """));
    eq(
        16d,
        eval(
            """
        (function (n) {
          let total = 0;
          for (let i=0; i<n; i++) {
            if (i===1) continue;
            let n=i+1;
            total+=n;
            { const i=n*2; total+=i; }
            if (i===2) break;
          }
          return total+n;
        })(4);
        """));
    eq(
        6d,
        eval(
            """
        (function(){
          let n=0;
          outer: for(let i=0;i<3;i++){
            for(let j=0;j<4;j++){if(j===2)continue outer; n++;}
          }
          return n;
        })();
        """));
    eq(42d, eval("(function(x){{const x=4;}{let x=1;}return x;})(42);"));
    eq(3d, eval("(function(){let x=1;{let a=2;x=a+1;}return x;})();"));
    fails(
        "ReferenceError",
        () -> eval("(function(){for(let i=0;i<2;i++){if(i)return x;let x=2;}})();"));
    fails("ReferenceError", () -> eval("(function(){let x=2;{x=4;let x;}})();"));
    fails("ReferenceError", () -> eval("(function(){for(let i=i;i<2;i++);})();"));
    fails("TypeError", () -> eval("(function(){for(let i=0;i<1;i++){const n=i;n++;}})();"));
    eq(
        "012",
        eval(
            "(function(){let a=[];for(let i=0;i<3;i++){a.push(()=>i);}return a.map(f=>f()).join('');})();"));
    eq(3d, eval("(function(){let n=0;for(let i=0;i<3;i++){n+=eval('i');}return n;})();"));
    eq(8d, eval("(function(){let n=3;{function f(){return n+5;}return f();}})();"));
    eq(6d, eval("(function(){let n=0;for(let i=0;i<3;i++){try{n+=i;}finally{n++;}}return n;})();"));
    eq(
        3d,
        eval("(function(){let sum=0;for(const k in {a:1,b:2}){sum+=k==='a'?1:2;}return sum;})();"));
    eq(
        true,
        eval(
            "Object.is(-4 % 2,-0) && Object.is(-0+-0,-0) && Object.is(new Float64Array([-0])[0],-0);"));
    eq(true, eval("Number.isNaN(0/0) && 1/0===Infinity && -1/0===-Infinity && (1/2)===0.5;"));
    eq(
        true,
        eval(
            "new Uint32Array([0xffffffff])[0] === 4294967295 && new Uint8ClampedArray([256])[0]===255;"));
    eq(true, eval("let z=-0; Object.is(z++,-0)&&z===1;"));
    eq(
        "3,4",
        eval(
            """
        const suffix = "m";
        const hit = n => n.parts.some(x => x.includes(suffix));
        [{parts:["s"]},{parts:["hi","me"],id:3},{parts:["m"],id:4}]
          .filter(hit).map(n => n.id).join(",");
        """));
    // The nested function may outlive the call. Preserve reads, writes, lexical this,
    // shadowed variables, direct eval and references in deeper closures.
    eq(42d, eval("(n => x => x+n)(40)(2)"));
    eq(3d, eval("(n => () => ++n)(2)()"));
    eq(5d, eval("(n => n => n+1)(7)(4)"));
    eq(23d, eval("(n => x => () => n+x)(20)(3)()"));
    eq(42d, eval("(n => () => eval('n'))(42)()"));
    eq(11d, eval("(n => { {let n=11; return () => n;} })(7)()"));
    eq(13d, eval("(function(n){return () => this.x;}).call({x:13},14)()"));
    eq(4d, eval("(function(n){return () => arguments[0];})(4)()"));
    eq(56d, eval("(function(n){return function(){return n;};})(56)()"));
  }
}
