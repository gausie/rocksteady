package ie.gaus.rocksteady;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.*;
import java.util.*;
import java.util.function.IntToDoubleFunction;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.mozilla.javascript.*;

public class Checks {
  // Calls that ran in a frame so far. A call served without one, by whichever tier, adds nothing.
  static long framed(Realm realm) {
    return realm.diagnostics().get("framedCalls");
  }

  static void fails(String kind, ThrowingCallable action) {
    assertThatThrownBy(action)
        .isInstanceOfSatisfying(
            JsException.class, e -> assertThat(e.kind().jsName()).isEqualTo(kind));
  }

  static Object eval(String js) {
    return new Realm().run(Engine.compile(js));
  }

  // Checks of strict-mode errors in scripts that have no directive.
  static Object strict(String js) {
    return Realm.builder().forceStrict().build().run(Engine.compileStrict(js));
  }

  public static void main(String[] args) throws Exception {
    switch (args[0]) {
      case "conformance" -> conformance();
      case "benchmark" -> benchmark();
      case "fileCache" -> {
        var realm = new Realm();
        assertThat(realm.runtime.scripts.run(Path.of(args[1]))).isEqualTo(Double.valueOf(args[2]));
        if (Files.isDirectory(Path.of(System.getProperty("rocksteady.cacheDir")))) {
          assertThat(
                  args[3].equals("hit")
                      ? realm.runtime.scripts.diskCacheHits() > 0
                          && realm.runtime.scripts.diskCacheMisses() == 0
                      : realm.runtime.scripts.diskCacheMisses() > 0)
              .isTrue();
        }
      }
    }
  }

  @Test
  void commaExpressions() {
    assertThat(
            eval(
                """
        let n = 0, seen = 0;
        if (n++, true) seen += n;
        while (n++, n < 3) seen += n;
        do { seen++; } while (seen++, seen < 6);
        try { throw n++, seen; } catch (value) { (n - 1) + ":" + value; }
        """))
        .isEqualTo("3:7");
    fails("SyntaxError", () -> eval("if (0,) {}"));
    fails("SyntaxError", () -> eval("for (const x of 0, []) {}"));
  }

  @Test
  void inferredCallsFollowRedefinitions() {
    var inferred = new Realm();
    assertThat(
            inferred.run(
                Engine.compile(
                    """
                function square(x){return x*x;}
                function score(a,b){let n=a+b;return square(n)+1;}
                const count=1+1;
                score(count,3);
                """)))
        .isEqualTo(26d);
    assertThat(inferred.run(Engine.compile("square=function(n){return n;}; score(2,3);")))
        .isEqualTo(6d);
    assertThat(inferred.run(Engine.compile("score('2',3);"))).isEqualTo("231");
    var automatic = new Realm();
    assertThat(
            automatic.run(
                Engine.compileTypeScript(
                    """
                function mul(a:number,b:number):number{return a*b;}
                function cost(n:number):number{return mul(n,3)+1;}
                cost(4);
                """)))
        .isEqualTo(13d);
  }

  @Test
  void destructuringAndSpread() {
    assertThat(eval("function f([{v=5}={},...tail]=[{},1,2]){return v+tail.length;}f();"))
        .isEqualTo(7d);
    assertThat(eval("const {a,...rest}={a:1,b:8};rest.b;")).isEqualTo(8d);
    assertThat(eval("const f=({x},...tail)=>x+tail[0];f({x:3},4);")).isEqualTo(7d);
    assertThat(eval("let x=1,y=2;[x,y]=[y,x];x;")).isEqualTo(2d);
    assertThat(
            eval(
                "let closed=0;function* g(){try{yield 1;yield 2;}finally{closed++;}}const"
                    + " [x]=g();closed;"))
        .isEqualTo(1d);
    assertThat(eval("let n=0;function* f([x=++n]=[]){yield x;}const it=f();n;")).isEqualTo(1d);
    fails("TypeError", () -> eval("function f({x}){}f(null);"));
    fails("SyntaxError", () -> Engine.compile("let [x,...y,z]=[];"));
    assertThat(eval("let total=0;for(const [x,y] of [[1,2],[3,4]]){total+=x+y;}total;"))
        .isEqualTo(10d);
    assertThat(eval("let a=[];for(let n of [1,2])a.push(()=>n);a[0]()+a[1]();")).isEqualTo(3d);
    assertThat(eval("function sum(a,b,c){return a+b+c;}sum(...[1,...[2],3]);")).isEqualTo(6d);
    assertThat(eval("const a={x:1};const b={...a,y:2};b.x+b.y;")).isEqualTo(3d);
    fails("SyntaxError", () -> Engine.compile("...a;"));
  }

  @Test
  void privateClassMembers() {
    assertThat(
            eval(
                "class A{#x=2;#add(y){return this.#x+y;} get(){return this.#add(3);}}new A().get();"))
        .isEqualTo(5d);
    assertThat(eval("class A{static a=1;static{this.a+=2;} x=A.a;[1]=this.x;}new A()[1];"))
        .isEqualTo(3d);
    assertThat(
            eval("class A{static #m([x=1]=[]){return x;}static get m(){return this.#m;}} A.m();"))
        .isEqualTo(1d);
    assertThat(
            eval(
                "class A { #a; set #x(v){this.#a=v;} get #x(){return this.#a;} run(){this.#x=7;return"
                    + " this.#x;}}new A().run();"))
        .isEqualTo(7d);
    fails("TypeError", () -> eval("class A{#n=4;f(o){return o.#n;}} new A().f({});"));
    fails("SyntaxError", () -> Engine.compile("class A{f(){return this.#absent;}}"));
    fails("SyntaxError", () -> Engine.compile("class A{#n;#n;}"));
  }

  @Test
  void functionNamesAndLengths() {
    assertThat(eval("const outer=function inner(){return inner.name;};outer();"))
        .isEqualTo("inner");
    assertThat(eval("const [f=(()=>{})]=[];f.name;")).isEqualTo("f");
    assertThat(eval("const [f=(0,function(){})]=[];f.name;")).isEqualTo("");
    assertThat(eval("function f(x,y=1,...z){}f.length;")).isEqualTo(1d);
    assertThat(
            eval(
                """
        const [a,b] = [1,2].map(n => (x, y=0) => n+x+y);
        Object.defineProperty(a, "name", {value:"kept"});
        delete a.length;
        a.extra = true;
        Object.defineProperty(a, "length", {value:3});
        [b.length,b.name,Reflect.ownKeys(a).join(","),a.length,a.name].join(":");
        """))
        .isEqualTo("1::name,extra,length:3:kept");
    assertThat(
            eval(
                """
        const abs = Math.abs;
        const old = abs.name + ':' + abs.length;
        Object.defineProperty(abs, "name", {value:"renamed"});
        old + ':' + abs.name + ':' + abs.length;
        """))
        .isEqualTo("abs:1:renamed:1");
  }

  @Test
  void propertyDefinitionsAndWrappers() {
    assertThat(eval("({get ['x'](){return 42;}}).x;")).isEqualTo(42d);
    assertThat(eval("let o={};Object.defineProperties(o,{x:{value:3}});o.x;")).isEqualTo(3d);
    assertThat(
            eval(
                "let o={};try{Object.defineProperties(o,{a:{value:1},b:{get:2}});}catch(e){} !('a' in"
                    + " o);"))
        .isEqualTo(true);
    assertThat(eval("const o=Object.create(null,{x:{get(){return 7;}}});Object.freeze(o);o.x;"))
        .isEqualTo(7d);
    assertThat(eval("let o=Object.seal({x:1});Object.isSealed(o)&&!Object.isFrozen(o);"))
        .isEqualTo(true);
    assertThat(eval("new Number(41).valueOf()+1;")).isEqualTo(42d);
    assertThat(eval("new String('abc')[1];")).isEqualTo("b");
    assertThat(eval("new Boolean(false) instanceof Boolean;")).isEqualTo(true);
    assertThat(eval("Object.fromEntries([['x',3]]).x;")).isEqualTo(3d);
  }

  @Test
  void arrayMethods() {
    assertThat(
            eval(
                "Array.prototype.reduceRight.call({0:2,get 1(){return 4;},length:2},(a,b)=>a+b,'');"))
        .isEqualTo("42");
    assertThat(
            eval(
                """
            const log = [];
            const target = {255: 4, 256: 5, length: 257};
            const p = new Proxy(target, {get(o, k) {
              if (k !== 'length') log.push(typeof k + ':' + k);
              return o[k];
            }});
            Array.prototype.forEach.call(p, (_, i) => log.push(typeof i + ':' + i));
            log.join(',');
            """))
        .isEqualTo("string:255,number:255,string:256,number:256");
    assertThat(eval("Array.prototype.at.call({4294967296:6,length:4294967297},-1)")).isEqualTo(6d);
    assertThat(eval("[1,,1].lastIndexOf(1);")).isEqualTo(2d);
    assertThat(eval("[1,,1].lastIndexOf(1,-4);")).isEqualTo(-1d);
    assertThat(
            eval(
                "let b=new ArrayBuffer(4,{maxByteLength:8});Reflect.preventExtensions(new"
                    + " Uint8Array(b,0,1));"))
        .isEqualTo(false);
    fails("TypeError", () -> eval("Object.seal(new Uint8Array(1));"));
    assertThat(
            eval(
                "let a=new Uint8Array(1);Object.defineProperty(a,'length',{value:0});[...a].length;"))
        .isEqualTo(1d);
    assertThat(eval("Object.keys(/a/.exec('a')).join();")).isEqualTo("0,index,input,groups");
    assertThat(
            eval(
                "Object.defineProperty(Array.prototype,0,{set(){throw 1;}});[].toSpliced(0,0,1)[0];"))
        .isEqualTo(1d);
    assertThat(eval("Array.from([1,2,3],x=>x*2).join();")).isEqualTo("2,4,6");
    assertThat(eval("let a=[1,2,3];a.splice(1,1,4,5);a.join();")).isEqualTo("1,4,5,3");
    assertThat(eval("[1,2,3].copyWithin(0,1).join();")).isEqualTo("2,3,3");
    assertThat(eval("[[1],[2,3]].flat().join();")).isEqualTo("1,2,3");
    assertThat(eval("let a=[,2];let b=a.toReversed();(1 in b)&&!(0 in a);")).isEqualTo(true);
    assertThat(eval("[3,1].toSorted((a,b)=>a-b).join();")).isEqualTo("1,3");
    assertThat(eval("const it=[4].values();it.next().value;")).isEqualTo(4d);
    fails("TypeError", () -> eval("delete Array.prototype[Symbol.iterator];const [n]=[1];"));
  }

  @Test
  void typedArraysAndDataViews() {
    assertThat(
            eval(
                "let b=new ArrayBuffer(4);let d=new"
                    + " DataView(b);d.setUint16(1,4660,true);d.getUint16(1,true);"))
        .isEqualTo(4660d);
    assertThat(
            eval(
                "let n=0;let a=new Uint8Array(3);a.fill({valueOf(){n++;return 2}});a.join()+':'+n;"))
        .isEqualTo("2,2,2:1");
    assertThat(
            eval(
                "let a=new Uint8Array([1,2]);let b=new"
                    + " Uint8Array(a.buffer.sliceToImmutable(1));a[1]=3;b[0]===2&&!Reflect.set(b,'0',4)&&!Object.getOwnPropertyDescriptor(b,'0').writable;"))
        .isEqualTo(true);
    assertThat(eval("class T extends Uint16Array{} T.from([2,3]) instanceof T;")).isEqualTo(true);
    assertThat(eval("String(Number.MIN_VALUE);")).isEqualTo("5e-324");
    assertThat(
            eval(
                "let x=[1,2];Reflect.set(x,'length',{valueOf(){Object.defineProperty(x,'length',{writable:false});return"
                    + " 0}});"))
        .isEqualTo(false);
    fails("RangeError", () -> eval("Array.prototype.slice.call({length:2**32},0,2**32);"));
    assertThat(
            eval("class A extends Array {} let a=A.from([1,2]);a instanceof A&&a.slice().join();"))
        .isEqualTo("1,2");
    assertThat(eval("Array.prototype.toString.call(false);")).isEqualTo("[object Boolean]");
    assertThat(eval("new Uint8Array([257,-1])[1];")).isEqualTo(255d);
    assertThat(eval("new Int16Array([11,30,2]).sort().join(',');")).isEqualTo("2,11,30");
    assertThat(eval("let t=new Uint8Array([1,2,3]);t.set(t.subarray(0,2),1);t.join(',');"))
        .isEqualTo("1,1,2");
    assertThat(
            eval(
                "let b=new ArrayBuffer(2,{maxByteLength:8});let t=new"
                    + " Uint16Array(b);b.resize(8);t.length;"))
        .isEqualTo(4d);
    assertThat(eval("new BigUint64Array([-1n])[0];"))
        .isEqualTo(new java.math.BigInteger("18446744073709551615"));
    fails("RangeError", () -> eval("new DataView(new ArrayBuffer(1)).getInt32(0);"));
    fails(
        "TypeError",
        () -> eval("let b=new ArrayBuffer(2);let v=new DataView(b);b.transfer();v.getUint8(0);"));
    assertThat(eval("Object.hasOwn(new Uint8Array(1),'0');")).isEqualTo(true);
    fails(
        "TypeError",
        () ->
            eval(
                "let b=new ArrayBuffer(2,{maxByteLength:4});let t=new"
                    + " Uint8Array(b);Object.defineProperty(t,'length',{value:4});Array.prototype.sort.call(t,function(){b.resize(4);return"
                    + " 0;});"));
  }

  @Test
  void setsAndMaps() {
    assertThat(
            eval(
                "let s=new Set([1,2,3]);let"
                    + " a=[];s.forEach(x=>{a.push(x);if(x===1){s.delete(1);s.delete(2);s.add(4);}});a.join(',');"))
        .isEqualTo("1,3,4");
    assertThat(eval("new Map([[NaN,1],[NaN,2],[0,3],[-0,4]]).size;")).isEqualTo(2d);
    assertThat(eval("Array.from(new Set([1,2]).symmetricDifference(new Set([2,3]))).join(',');"))
        .isEqualTo("1,3");
    fails("TypeError", () -> eval("new WeakSet([Symbol.for('key')]);"));
    assertThat(eval("let k=Symbol();new WeakMap([[k,4]]).get(k);")).isEqualTo(4d);
  }

  @Test
  void stringsAndDates() {
    assertThat(eval("'a--b'.split('-').join(',');")).isEqualTo("a,,b");
    assertThat(eval("'ab'.replaceAll('','-');")).isEqualTo("-a-b-");
    assertThat(eval("'\\uFEFFa\\u00A0'.trim();")).isEqualTo("a");
    assertThat(eval("'\\ud800'.isWellFormed();")).isEqualTo(false);
    fails("TypeError", () -> eval("''.concat({toString:String.prototype.toString});"));
    assertThat(eval("new Date(Date.UTC(2000,2,0)).toISOString();"))
        .isEqualTo("2000-02-29T00:00:00.000Z");
    assertThat(eval("Date.parse(new Date(0).toString());")).isEqualTo(0d);
    assertThat(eval("Date.parse(new Date(0).toUTCString());")).isEqualTo(0d);
    assertThat(eval("new Date('1969-12-31T23:59:59.999Z').getTime();")).isEqualTo(-1d);
    assertThat(eval("let d=new Date(NaN);d.setUTCFullYear(2001);d.getUTCFullYear();"))
        .isEqualTo(2001d);
    assertThat(eval("new Date(Infinity).toJSON();")).isNull();
    fails("RangeError", () -> eval("new Date(8640000000000001).toISOString();"));
  }

  @Test
  void iteratorHelpersAndComputedKeys() {
    assertThat(eval("let x={[Symbol.toPrimitive](hint){return hint;}};x+'';")).isEqualTo("default");
    assertThat(eval("Array.prototype.map=null;new Uint8Array([2]).map(x=>x+1)[0];")).isEqualTo(3d);
    assertThat(
            eval(
                "let a=[];a.constructor===Array&&''.constructor===String&&(1).constructor===Number;"))
        .isEqualTo(true);
    assertThat(eval("Iterator.from([1,2,3]).drop(1).map(x=>2*x).toArray().join(',');"))
        .isEqualTo("4,6");
    assertThat(
            eval(
                "let n=0;function* g(){try{yield 1;yield 2;}finally{n++;}}g().take(1).toArray();n;"))
        .isEqualTo(1d);
    assertThat(eval("Iterator.concat([1],new Set([2])).toArray().join(',');")).isEqualTo("1,2");
    fails("TypeError", () -> eval("Iterator.from([]).windows(0.5);"));
    assertThat(eval("let a=[];for(let i=0;i<3;i++)a.push(()=>i);`v${a[1]()}=${1_000}`;"))
        .isEqualTo("v1=1000");
    assertThat(eval("function* g(){}let o={[g()]:1};o[String(g())];")).isEqualTo(1d);
    assertThat(
            eval("let s=Symbol();let k={[Symbol.toPrimitive](){return s;}};let o={[k]:'x'};o[s];"))
        .isEqualTo("x");
  }

  @Test
  void regExpMatchesAndSuperCalls() {
    assertThat(eval("'ab AB'.match(/ab/gi).join(',');")).isEqualTo("ab,AB");
    assertThat(eval("/(?<letter>b)/.exec('abc').groups.letter;")).isEqualTo("b");
    assertThat(eval("'ab'.replace(/(a)(b)/,'$2-$1');")).isEqualTo("b-a");
    assertThat(eval("let x=0;try{null[{toString(){x++;}}]++;}catch(e){}x;")).isEqualTo(0d);
    assertThat(eval("Math.max.apply(null,[1,3,2]);")).isEqualTo(3d);
    assertThat(
            eval(
                "class A{constructor(x){this.x=x;}f(){return this.x;}}class B extends A{z=2;f(){return"
                    + " super.f()+this.z;}}new B(5).f();"))
        .isEqualTo(7d);
    assertThat(
            eval(
                "class I extends Iterator{next(){return {done:true};}}new I() instanceof Iterator;"))
        .isEqualTo(true);
    fails(
        "ReferenceError",
        () -> eval("class A{}class B extends A{constructor(){this.x=1;super();}}new B();"));
    fails("SyntaxError", () -> eval("new.target;"));
  }

  @Test
  void temporalAndDateTimeFormat() {
    assertThat(eval("Temporal.PlainDate.from('2024-01-31').add({months:1}).toString();"))
        .isEqualTo("2024-02-29");
    assertThat(eval("new Temporal.Instant(-1n).toString();"))
        .isEqualTo("1969-12-31T23:59:59.999999999Z");
    assertThat(eval("Temporal.Duration.from({seconds:1,milliseconds:250}).toString();"))
        .isEqualTo("PT1.25S");
    assertThat(
            eval(
                "let a=new"
                    + " Temporal.ZonedDateTime(0n,'asia/calcutta');a.timeZoneId==='Asia/Calcutta'&&a.equals(new"
                    + " Temporal.ZonedDateTime(0n,'Asia/Kolkata'));"))
        .isEqualTo(true);
    assertThat(eval("new Temporal.ZonedDateTime(0n,'+23:59').toPlainTime().toString();"))
        .isEqualTo("23:59:00");
    assertThat(
            eval(
                "Temporal.ZonedDateTime.from('2020-03-08T12:00[America/New_York]').round('day').day;"))
        .isEqualTo(8d);
    assertThat(
            eval(
                "new Intl.DateTimeFormat('en',{minute:'numeric',second:'numeric',fractionalSecondDigits:2,timeZone:'UTC'}).format(123234);"))
        .isEqualTo("02:03.23");
    assertThat(
            eval(
                "new Intl.DateTimeFormat('en-u-ca-chinese',{year:'numeric',timeZone:'UTC'}).formatToParts(0)[0].type;"))
        .isEqualTo("relatedYear");
    assertThat(
            eval("Temporal.ZonedDateTime.from('2020-03-08T00:00[America/New_York]').hoursInDay;"))
        .isEqualTo(23d);
    fails(
        "RangeError",
        () -> eval("Temporal.PlainDate.from({year:2023,month:2,day:29},{overflow:'reject'});"));
  }

  @Test
  void newTargetSuperAndEarlyErrors() {
    assertThat(eval("function F(){this.ok=(()=>eval('new.target'))()===F;}new F().ok;"))
        .isEqualTo(true);
    assertThat(
            eval(
                "class A{constructor(){this.x=3;}}class B extends"
                    + " A{constructor(){super(Object.setPrototypeOf(B,null));}}new B().x;"))
        .isEqualTo(3d);
    fails("SyntaxError", () -> eval("({set x(...a){}});"));
    fails(
        "ReferenceError",
        () -> eval("class D extends Object{constructor(){super[super()]}}new D();"));
    fails("SyntaxError", () -> eval("function foo(a=1){let a;}"));
    fails("TypeError", () -> eval("Symbol.prototype.valueOf();"));
    assertThat(eval("Number.MIN_VALUE.toExponential();")).isEqualTo("5e-324");
    assertThat(eval("Date.parse('1997-3-8 1:1:1')===Date.parse('1997-03-08T01:01:01');"))
        .isEqualTo(true);
    fails(
        "TypeError",
        () ->
            eval(
                "let t=function(){}.bind(null);Object.defineProperty(t,'prototype',{get(){throw"
                    + " 42;}});Reflect.construct(Int32Array,[Symbol()],t);"));
    fails("SyntaxError", () -> eval("function f(){eval('super()');} f();"));
  }

  @Test
  void reflectProxyAndAtomics() {
    assertThat(eval("let p=new Proxy({x:3},{get(t,k,r){return Reflect.get(t,k,r)+1;}});p.x;"))
        .isEqualTo(4d);
    assertThat(eval("let o={};Reflect.set(o,'k',1);o.k;")).isEqualTo(1d);
    fails("TypeError", () -> eval("Reflect.construct(function(){},[],Array.prototype.map);"));
    fails("TypeError", () -> eval("let v=Proxy.revocable({},{});v.revoke();v.proxy.x;"));
    assertThat(eval("let t=new Uint8Array([255]);Atomics.add(t,0,1);Atomics.load(t,0);"))
        .isEqualTo(0d);
    assertThat(eval("let t=new Int32Array([2]);Atomics.compareExchange(t,0,2,7);")).isEqualTo(2d);
    fails("TypeError", () -> eval("Atomics.wait(new Int32Array(new SharedArrayBuffer(4)),0,0);"));
    var waits = new Realm();
    assertThat(
            waits.run(
                Engine.compile(
                    """
                let a=new Int32Array(new SharedArrayBuffer(8)), log='';
                Atomics.waitAsync(a,1,0).value.then(v=>{log+='a'+v});
                Atomics.waitAsync(a,1,0).value.then(v=>{log+='b'+v});
                Atomics.notify(new Int32Array(a.buffer,4),0,1);
                """)))
        .isEqualTo(1d);
    waits.drainJobs();
    assertThat(waits.run(Engine.compile("log;"))).isEqualTo("aok");
    assertThat(waits.run(Engine.compile("Atomics.notify(a,1);"))).isEqualTo(1d);
    waits.drainJobs();
    assertThat(waits.run(Engine.compile("log;"))).isEqualTo("aokbok");
  }

  @Test
  void encodingJsonAndGlobalFunctions() {
    assertThat(eval("Uint8Array.fromBase64(Uint8Array.fromHex('aAfF').toBase64()).toHex();"))
        .isEqualTo("aaff");
    fails("SyntaxError", () -> eval("Uint8Array.fromHex('f');"));
    assertThat(eval("JSON.parse('12345678901234567890',(k,v,c)=>c.source);"))
        .isEqualTo("12345678901234567890");
    assertThat(eval("JSON.stringify([1,JSON.rawJSON('2'),undefined]);")).isEqualTo("[1,2,null]");
    fails("SyntaxError", () -> eval("JSON.parse('[1,]');"));
    fails("TypeError", () -> eval("let x={};x.x=x;JSON.stringify(x);"));
    assertThat(eval("parseInt(' 0xFF!',16);")).isEqualTo(255d);
    assertThat(eval("parseFloat('-1.25e2px');")).isEqualTo(-125d);
    assertThat(eval("decodeURI(encodeURIComponent('😀')+'#%23');")).isEqualTo("😀#%23");
    fails("URIError", () -> eval("decodeURIComponent('%C0%80');"));
    assertThat(eval("let n=0;try{throw {x:9};}catch({x}){n=x;}n;")).isEqualTo(9d);
    assertThat(eval("new Function('a','return a+1;')(4);")).isEqualTo(5d);
    assertThat(eval("let f=(x)=>x*2;f.toString();")).isEqualTo("(x)=>x*2");
    assertThat(eval("String.raw`x\\n${4}`;")).isEqualTo("x\\n4");
    assertThat(eval("delete globalThis.JSON;typeof JSON==='undefined';")).isEqualTo(true);
    assertThat(eval("let n=0;do{n++;}while(n<2);n;")).isEqualTo(2d);
  }

  @Test
  void explicitResourceManagement() {
    assertThat(
            eval(
                "let s=''; function f(){using a={[Symbol.dispose](){s+='a'}},"
                    + " b={[Symbol.dispose](){s+='b'}};return 3} f()+s;"))
        .isEqualTo("3ba");
    assertThat(
            eval(
                "let n;try{using a={[Symbol.dispose](){throw 1}};throw"
                    + " 2}catch(e){n=e.error*10+e.suppressed}n;"))
        .isEqualTo(12d);
    assertThat(
            eval(
                "let s='', d=new"
                    + " DisposableStack();d.defer(()=>s+='a');d.defer(()=>s+='b');d.move().dispose();s;"))
        .isEqualTo("ba");
  }

  @Test
  void intlNumberFormatAndLocale() {
    fails("RangeError", () -> eval("Intl.getCanonicalLocales('de-1996-1996');"));
    fails("RangeError", () -> eval("Intl.getCanonicalLocales('no-nyn');"));
    assertThat(eval("Intl.getCanonicalLocales(['en-us','en-US']).join();")).isEqualTo("en-US");
    assertThat(eval("new Intl.NumberFormat('en-US',{minimumFractionDigits:2}).format(1234.5);"))
        .isEqualTo("1,234.50");
    assertThat(
            eval(
                "new Intl.NumberFormat('en',{roundingMode:'halfEven',maximumFractionDigits:1}).format(-1.25);"))
        .isEqualTo("-1.2");
    assertThat(eval("new Intl.NumberFormat('en',{notation:'engineering'}).format(0.00001234);"))
        .isEqualTo("12.34E-6");
    assertThat(eval("new Intl.NumberFormat('en',{signDisplay:'negative'}).format(-0.0001);"))
        .isEqualTo("0");
    assertThat(eval("new Intl.NumberFormat('en-US',{notation:'compact'}).format(9876);"))
        .isEqualTo("9.9K");
    assertThat(eval("new Intl.NumberFormat('en-IN').format(12345678);")).isEqualTo("1,23,45,678");
    assertThat(
            eval("new Intl.NumberFormat('en').formatRange('9007199254740992','9007199254740993');"))
        .isEqualTo("9,007,199,254,740,992–9,007,199,254,740,993");
    assertThat(eval("new Intl.NumberFormat('en-u-nu-hanidec').format(123);")).isEqualTo("一二三");
    assertThat(
            eval(
                "let obj=Object.create(Intl.NumberFormat.prototype);Intl.NumberFormat.call(obj,'en')===obj"
                    + " && obj.format(1)==='1';"))
        .isEqualTo(true);
    assertThat(eval("new Intl.Locale('zh-TW-u-nu-latn').maximize().toString();"))
        .isEqualTo("zh-Hant-TW-u-nu-latn");
    assertThat(eval("new Intl.Locale('en-Latn-US').minimize().toString();")).isEqualTo("en");
    assertThat(eval("new Intl.Locale('en-US',{firstDayOfWeek:1}).getWeekInfo().firstDay;"))
        .isEqualTo(1d);
    assertThat(eval("new Intl.Locale('ar-Latn').getTextInfo().direction;")).isEqualTo("ltr");
    assertThat(eval("new Intl.Locale('en-US').getTimeZones().includes('America/New_York');"))
        .isEqualTo(true);
    fails("RangeError", () -> eval("new Intl.Locale('en',{variants:'fonipa-FONIPA'});"));
  }

  @Test
  void intlDurationRelativeAndListFormats() {
    assertThat(
            eval(
                "new Intl.DurationFormat('en',{style:'digital',fractionalDigits:2}).format('-PT3M4.129S');"))
        .isEqualTo("-0:03:04.12");
    assertThat(
            eval(
                "Temporal.Duration.from('PT1.000000001S').toLocaleString('en',{style:'digital'});"))
        .isEqualTo("0:00:01.000000001");
    assertThat(eval("new Intl.DurationFormat('en').formatToParts({seconds:2})[0].unit;"))
        .isEqualTo("second");
    assertThat(eval("new Intl.RelativeTimeFormat('en',{numeric:'auto'}).format(0,'seconds');"))
        .isEqualTo("now");
    assertThat(eval("new Intl.RelativeTimeFormat('pl').format(2,'day');")).isEqualTo("za 2 dni");
    assertThat(eval("new Intl.ListFormat('en',{style:'short'}).format(['a','b','c']);"))
        .isEqualTo("a, b, & c");
  }

  @Test
  void groupingAndLegacyMethods() {
    assertThat(
            eval(
                "let g=Object.groupBy([1,2,3],n=>n===2?'__proto__':'x');Object.getPrototypeOf(g)===null&&g.x.length===2&&g.__proto__[0]===2;"))
        .isEqualTo(true);
    assertThat(eval("let k={};Map.groupBy([1,2],()=>k).get(k).length;")).isEqualTo(2d);
    assertThat(eval("(999.75).toPrecision(3);")).isEqualTo("1.00e+3");
    assertThat(eval("'x'.link('a\"b');")).isEqualTo("<a href=\"a&quot;b\">x</a>");
    assertThat(
            eval(
                "let o={};o.__defineGetter__('answer',()=>42);o.answer===42&&Object.getPrototypeOf(o)===o.__proto__;"))
        .isEqualTo(true);
    assertThat(eval("'ä'.localeCompare('a\\u0308');")).isEqualTo(0d);
    fails("TypeError", () -> eval("'test'.includes(/t/);"));
    fails("TypeError", () -> eval("Object.setPrototypeOf(Object.prototype,{});"));
    fails("TypeError", () -> eval("Object.freeze(new Int32Array(2));"));
    assertThat(eval("new Intl.NumberFormat('en-US').formatToParts(1234.5)[1].type;"))
        .isEqualTo("group");
    fails("RangeError", () -> eval("new Intl.NumberFormat('en',{maximumFractionDigits:-1});"));
  }

  @Test
  void temporalCalendarsAndDurations() {
    assertThat(
            eval(
                "let a=new"
                    + " Uint8Array([4]);a.constructor={[Symbol.species]:Uint16Array};a.map(x=>x+256)[0];"))
        .isEqualTo(260d);
    assertThat(eval("new Uint8Array([1,2]).toLocaleString('en-US');")).isEqualTo("1,2");
    assertThat(eval("new Date('2024-03-10T00:00:00Z').toTemporalInstant().toString();"))
        .isEqualTo("2024-03-10T00:00:00Z");
    assertThat(
            eval(
                "let t=Temporal.ZonedDateTime.from('2024-03-10T00:00[America/New_York]');t.until(t.add({hours:23}),{largestUnit:'day'}).toString();"))
        .isEqualTo("P1D");
    assertThat(eval("Temporal.PlainDate.from('1872-12-31[u-ca=japanese]').era;")).isEqualTo("ce");
    assertThat(eval("Temporal.Duration.from({nanoseconds:1e21}).nanoseconds;")).isEqualTo(1e21);
    assertThat(eval("Temporal.Duration.from({nanoseconds:1e21}).toString();"))
        .isEqualTo("PT1000000000000S");
    assertThat(
            eval(
                "Temporal.Duration.from({nanoseconds:1e21}).subtract({nanoseconds:1e21}).nanoseconds;"))
        .isEqualTo(0d);
    fails("RangeError", () -> eval("Temporal.Duration.from({nanoseconds:1e25});"));
    assertThat(eval("Temporal.PlainDate.from('1987-07-26[u-ca=chinese]').monthCode;"))
        .isEqualTo("M06L");
    assertThat(eval("Temporal.PlainDate.from('2027-02-06[u-ca=chinese]').dayOfYear;"))
        .isEqualTo(1d);
    assertThat(eval("Temporal.PlainDate.from('2030-02-03[u-ca=chinese]').dayOfYear;"))
        .isEqualTo(1d);
    assertThat(
            eval("Temporal.PlainMonthDay.from({calendar:'hebrew',monthCode:'M05L',day:31}).day;"))
        .isEqualTo(30d);
    assertThat(eval("1 <!-- ignored\n --> ignored too\n;")).isEqualTo(1d);
    assertThat(eval("Date.UTC(1970,0,213503982336,0,0,0,-18446744073709552000);"))
        .isEqualTo(34447360d);
    assertThat(eval("'AΣ'.toLowerCase();")).isEqualTo("aς");
    assertThat(
            eval("let a=new Uint8Array(4);try{a.setFromBase64('AQIDBA===')}catch(e){}a.join(',');"))
        .isEqualTo("1,2,3,0");
  }

  @Test
  void intlCanonicalizationAndCalendars() {
    fails(
        "SyntaxError",
        () -> eval("Uint8Array.fromBase64('A#',{lastChunkHandling:'stop-before-partial'});"));
    assertThat(eval("Intl.getCanonicalLocales('sh')[0];")).isEqualTo("sr-Latn");
    assertThat(eval("Intl.getCanonicalLocales('en-t-m0-din-k0-qwertz')[0];"))
        .isEqualTo("en-t-k0-qwertz-m0-din");
    assertThat(eval("new Intl.DisplayNames('en',{type:'calendar'}).of('buddhist');"))
        .isEqualTo("Buddhist Calendar");
    assertThat(eval("new Intl.PluralRules('ar').select(3);")).isEqualTo("few");
    assertThat(eval("new Intl.Collator('en',{numeric:true}).compare('9','10')<0;")).isEqualTo(true);
    assertThat(eval("new Intl.Collator('en',{collation:'emoji'}).compare('😀','😃')<0;"))
        .isEqualTo(true);
    assertThat(eval("let s=new Intl.Segmenter().segment('ab');s.containing(0)!==s.containing(0);"))
        .isEqualTo(true);
    assertThat(eval("Intl.DateTimeFormat('de',{timeZone:'UTC'}).format(86400000);"))
        .isEqualTo("2.1.1970");
    assertThat(eval("let n=0,o={x:4},key={toString(){n++;return 'x'}};o[key]++;n;")).isEqualTo(1d);
    assertThat(
            eval(
                "let p={get x(){return this.y}},o={__proto__:p,y:6,m(){return ()=>super.x}};o.m()();"))
        .isEqualTo(6d);
    fails("ReferenceError", () -> eval("let o={m(){delete super.x}};o.m();"));
    fails("TypeError", () -> eval("Date.prototype.toLocaleString.call({});"));
    assertThat(
            eval(
                "let d=Temporal.PlainDate.from('2023-09-16').withCalendar('hebrew');[d.year,d.monthCode,d.day].join('-');"))
        .isEqualTo("5784-M01-1");
    assertThat(
            eval(
                "Temporal.PlainDate.from({year:1739,month:13,day:6,calendar:'coptic'}).add({days:1}).toString();"))
        .isEqualTo("2023-09-12[u-ca=coptic]");
    assertThat(eval("new Temporal.PlainDate(2019,5,1,'japanese').era;")).isEqualTo("reiwa");
    assertThat(eval("new Temporal.PlainDate(2020,1,1,'islamicc').calendarId;"))
        .isEqualTo("islamic-civil");
  }

  @Test
  void argumentsAndAssignmentTargets() {
    assertThat(eval("let n=0;outer:while(true){n=3;break outer;}n;")).isEqualTo(3d);
    assertThat(eval("let x=8;switch(x){case 8:let x=4;break;}x;")).isEqualTo(8d);
    fails("SyntaxError", () -> eval("class A{m(x=1){'use strict';}}"));
    fails("SyntaxError", () -> eval("class A{x=()=>arguments}"));
    fails("SyntaxError", () -> eval("class A{m(){super()}}"));
    fails("SyntaxError", () -> eval("const x=07n;"));
    assertThat(eval("/(?i-:hello)/.test('HELLO');")).isEqualTo(true);
    fails("SyntaxError", () -> Engine.compile("/(?s-s:a)/;"));
    fails("SyntaxError", () -> Engine.compile("/" + (char) 92 + "p{ASCII=Y}/u;"));
    fails("SyntaxError", () -> Engine.compile("/(?<2x>a)/;"));
    assertThat(
            eval(
                "let a=[2];function read(o,i){return o[i]}let"
                    + " b=[read(a,-0)];Object.defineProperty(a,'0',{get(){return"
                    + " 6},configurable:true});b.push(read(a,0));delete"
                    + " a[0];Array.prototype[0]=8;b.push(read(a,0),read({'-1':4},-1));b.join(',');"))
        .isEqualTo("2,6,8,4");
    assertThat(eval("'az'[1];")).isEqualTo("z");
    assertThat(eval("let a=new Uint8Array([7]);a[0];")).isEqualTo(7d);
    assertThat(eval("function f(){return [...arguments].join();}f(1,2);")).isEqualTo("1,2");
    assertThat(eval("function f(){return Object.prototype.toString.call(arguments);}f();"))
        .isEqualTo("[object Arguments]");
    fails("TypeError", () -> eval("function f(){'use strict';return arguments.callee;}f();"));
    assertThat(eval("function f(){return arguments.callee===f;}f();")).isEqualTo(true);
    assertThat(eval("let x=1;(x)+=3;x;")).isEqualTo(4d);
    assertThat(eval("let obj={};for(obj.x of [4,5]){}obj.x;")).isEqualTo(5d);
    fails("SyntaxError", () -> strict("f()=1;"));
    fails("SyntaxError", () -> strict("for(f() of []){}"));
  }

  @Test
  void derivedConstructorsAndPrivateBrandChecks() {
    assertThat(eval("class C extends Object{constructor(){}}try{new C()}catch(e){e.name;}"))
        .isEqualTo("ReferenceError");
    assertThat(
            eval("class C extends Object{constructor(){return 3;}}try{new C()}catch(e){e.name;}"))
        .isEqualTo("TypeError");
    assertThat(eval("class C{\\u0067et\nx=4;}new C().x;")).isEqualTo(4d);
    assertThat(eval("class C{#x;static has(v){return #x in v;}} C.has(new C())&&!C.has({});"))
        .isEqualTo(true);
    assertThat(eval("class C{get #x(){throw 1;} has(){return #x in this;}} new C().has();"))
        .isEqualTo(true);
    fails("TypeError", () -> eval("class C{#x;check(){return #x in 1;}}new C().check();"));
    fails("SyntaxError", () -> eval("class C{#x;f(){delete (this.#x);}}"));
    fails("SyntaxError", () -> eval("class C{#x;f(){return super.#x;}}"));
    fails("SyntaxError", () -> eval("class C{get #x(){} static set #x(v){}}"));
  }

  @Test
  void completionsThroughFinallyAndLoops() {
    assertThat(
            eval(
                "let s=''; for(let i=0;i<2;i++){try{try{continue;}finally{s+='a'}}finally{s+='b'}}s;"))
        .isEqualTo("abab");
    assertThat(eval("function f(){while(true){try{return 1;}finally{break;}}return 2;}f();"))
        .isEqualTo(2d);
    assertThat(eval("let x=0;try{while(true){try{break;}finally{x++;}}throw 2;}catch(e){x+=e;}x;"))
        .isEqualTo(3d);
    assertThat(eval("let x=0;while(true){try{throw 1;}finally{x++;break;}}x;")).isEqualTo(1d);
    assertThat(eval("let s='',o={[Symbol.dispose](){s+='x'}};for(using r of [o,o]){continue;}s;"))
        .isEqualTo("xx");
    assertThat(eval("let s='';for(using of={[Symbol.dispose](){s+='x'}};;)break;s;"))
        .isEqualTo("x");
    assertThat(eval("6;{using x=null;}")).isEqualTo(6d);
    fails("SyntaxError", () -> eval("using x=null;"));
    fails("SyntaxError", () -> eval("for(using x in {}){}"));
    assertThat(
            eval(
                "let n=0;function* g(){try{yield 1;}finally{n++;}}function f(){for(let x of g())return"
                    + " x;}f();n;"))
        .isEqualTo(1d);
    assertThat(
            eval(
                "function* g(){try{yield 1;}finally{throw 3;}}try{for(let x of g())throw"
                    + " 7;}catch(e){e;}"))
        .isEqualTo(7d);
    assertThat(
            eval(
                "let n=0;function* g(){try{yield undefined;}finally{n++;}}try{let"
                    + " [x=missing]=g();}catch(e){}n;"))
        .isEqualTo(1d);
    assertThat(
            eval(
                "let n=0; a:b:for(let x of [1,2]){switch(x){case 1:n++;continue a;}n++;continue"
                    + " b;}n;"))
        .isEqualTo(2d);
    fails("SyntaxError", () -> eval("for(let x of []){var x;}"));
    fails("ReferenceError", () -> eval("let x=[1];for(let x of x){}"));
    assertThat(eval("42;for(let x of []){}")).isEqualTo(Engine.UNDEFINED);
  }

  @Test
  void moduleExportsAndStarConflicts() {
    assertThat(
            new Realm()
                .runModule("a", id -> "f(); export default function f(){f=2;}")
                .get("default"))
        .isEqualTo(2d);
    assertThat(
            new Realm()
                .runModule(
                    "a",
                    id -> "import f from 'a';export const n=f.name; export default function(){}")
                .get("n"))
        .isEqualTo("default");
    fails("SyntaxError", () -> new Realm().runModule("a", id -> "var f; function f(){}"));
    var stars =
        Map.of(
            "a",
            "export * from 'b';export * from 'c';",
            "b",
            "export let x=1;export default 4;export let y=2;",
            "c",
            "export let x=3;");
    assertThat(new Realm().runModule("a", stars::get)).isEqualTo(Map.of("y", 2d));
    fails(
        "SyntaxError",
        () ->
            new Realm()
                .runModule(
                    "main", id -> id.equals("main") ? "import {x} from 'a';" : stars.get(id)));
  }

  @Test
  void moduleReexportsDeferAndAttributes() {
    var reexport =
        Map.of(
            "a",
            "export * as b from 'b';",
            "b",
            "export default 4;export const y=2;",
            "main",
            "import f,{y} from 'b';import {b} from 'a';export default f+y+b.y;");
    assertThat(new Realm().runModule("main", reexport::get).get("default")).isEqualTo(8d);
    var deferred =
        Map.of(
            "a",
            "import defer * as ns from 'b';import defer * as again from 'b'; export const"
                + " ok=ns===again && ns.then===undefined && globalThis.runs===undefined && ns.x===1"
                + " && again.x===1 && globalThis.runs===1;",
            "b",
            "globalThis.runs=(globalThis.runs||0)+1;export const x=globalThis.runs;export let"
                + " then=1;");
    assertThat(new Realm().runModule("a", deferred::get).get("ok")).isEqualTo(true);
    fails(
        "TypeError",
        () -> new Realm().runModule("a", id -> "import defer * as self from 'a';self.x;"));
    var dataModules =
        Map.of(
            "a",
            "import j from 'data' with {type:'json'};import t from 'data' with {type:'text'};export"
                + " default j[0]+t;",
            "data",
            "[12]");
    assertThat(new Realm().runModule("a", dataModules::get).get("default")).isEqualTo("12[12]");
    fails(
        "SyntaxError",
        () -> new Realm().runModule("a", id -> "import 'x' with {type:'text','type':'json'};"));
    var quoted =
        Map.of(
            "a",
            "import {'*' as value,if as n} from 'b';export default value+n;",
            "b",
            "let x=20,y=22;export {x as '*',y as if};");
    assertThat(new Realm().runModule("a", quoted::get).get("default")).isEqualTo(42d);
    fails("SyntaxError", () -> new Realm().runModule("a", id -> "import {x as eval} from 'a';"));
  }

  @Test
  void literalsNamesAndParameterScopes() {
    assertThat(eval("Object(2n)+3n===5n && Object(10n).toString(2)==='1010';")).isEqualTo(true);
    assertThat(eval("let n=0;try{Symbol()*{valueOf(){n++;return 1;}}}catch(e){}n;")).isEqualTo(0d);
    assertThat(eval("[1e-7,1e-6,1e20,1e21].join();"))
        .isEqualTo("1e-7,0.000001,100000000000000000000,1e+21");
    assertThat(eval("({.5:1})['0.5'];")).isEqualTo(1d);
    fails("SyntaxError", () -> Engine.compile("/(?<a>.)\\k<b>/u;"));
    fails("SyntaxError", () -> Engine.compile("/(?<=x)+/;"));
    fails("SyntaxError", () -> Engine.compile("/x{10,3}/;"));
    fails("SyntaxError", () -> Engine.compile("/[a-\\d]/u;"));
    assertThat(eval("/\\k<a>(?<a>x)/.test('x');")).isEqualTo(true);
    assertThat(eval("/\\0/u.test(String.fromCharCode(0));")).isEqualTo(true);
    assertThat(eval("/ς/i.test('σ') && !/k/i.test('K') && /k/iu.test('K');")).isEqualTo(true);
    assertThat(eval("let x; x ??= ()=>0; x.name;")).isEqualTo("x");
    assertThat(eval("let k=Symbol(); ({[k](){}})[k].name;")).isEqualTo("");
    assertThat(eval("let obj={... 'ab'};obj[0]+obj[1];")).isEqualTo("ab");
    fails("TypeError", () -> eval("class C { static ['prototype'](){} }"));
    assertThat(eval("class C { #x=4; y=eval('this.#x'); } new C().y;")).isEqualTo(4d);
    fails("SyntaxError", () -> eval("class C { #x=4; y=(0,eval)('this.#x'); } new C();"));
    fails("SyntaxError", () -> eval("class C { static y=eval('arguments'); }"));
    assertThat(eval("let x=1; function f(read=()=>x){var x=2;return read()} f();")).isEqualTo(1d);
    assertThat(eval("function f(x=3, read=()=>x){var x; ++x; return read()+x} f();")).isEqualTo(7d);
    assertThat(eval("let x,y; for(x=0,y=0; x,y<3; ++y,x+=2){} x;")).isEqualTo(6d);
    fails("SyntaxError", () -> eval("for(false;false){}"));
    fails("SyntaxError", () -> eval("let x=0; x\n++;"));
    fails("SyntaxError", () -> eval("let x=0; ({x=1});"));
  }

  @Test
  void delegatedYieldAndDerivedClasses() {
    assertThat(
            eval(
                "function* g(){yield* {[Symbol.iterator](){return this},next(){return"
                    + " {value:1}},return(x){return {value:x+1,done:true}}};return 0}let"
                    + " i=g();i.next();i.return(7).value;"))
        .isEqualTo(8d);
    assertThat(eval("function* g(){yield* [1,2];return 0}let i=g();i.next();i.return(3).value;"))
        .isEqualTo(3d);
    assertThat(eval("let C=class {static id=this.name};C.id;")).isEqualTo("C");
    assertThat(eval("class C{ ['x']=()=>1 }new C().x.name;")).isEqualTo("x");
    assertThat(
            eval(
                "let read;class A{}class B extends (read=()=>B,A){}let"
                    + " saved=B;B=null;read()===saved;"))
        .isEqualTo(true);
    assertThat(eval("function f(){return 1} let x=f();function f(){return 2} x;")).isEqualTo(2d);
    fails("SyntaxError", () -> strict("{function f(){} function f(){}}"));
    assertThat(
            eval(
                "function f(){} f.prototype;"
                    + " Object.getOwnPropertyDescriptor(f,'prototype').configurable;"))
        .isEqualTo(false);
    assertThat(
            eval(
                "class B{} class C extends B{constructor(){let"
                    + " f=()=>this;(()=>super())();this.ok=f()===this}}new C().ok;"))
        .isEqualTo(true);
    fails(
        "TypeError",
        () ->
            eval(
                "class B{constructor(o){return o}}class C extends B{#x;}let o={};new C(o);new"
                    + " C(o);"));
    assertThat(
            eval(
                "let x;class B{constructor(){return new"
                    + " Proxy({},{defineProperty(o,k,d){x=d.value;return true}})}}class C extends"
                    + " B{y=4}new C();x;"))
        .isEqualTo(4d);
  }

  @Test
  void decorators() {
    assertThat(
            eval(
                "function inc(_,ctx){return {init:x=>x+1}} function twice(f){return function(){return"
                    + " 2*f.call(this)}} class C{@inc accessor x=3; @twice getX(){return this.x}}new"
                    + " C().getX();"))
        .isEqualTo(8d);
    assertThat(
            eval(
                "function tag(value,ctx){ctx.addInitializer(function(){this.tag=ctx.name})}@tag class"
                    + " C{} C.tag;"))
        .isEqualTo("C");
    assertThat(
            eval(
                "let read;function inspect(_,ctx){read=ctx.access.get}class C{@inspect #x=2}read(new"
                    + " C());"))
        .isEqualTo(2d);
    fails("TypeError", () -> eval("function bad(){return 3}@bad class C{}"));
    assertThat(eval("const X=(class {});X.name;")).isEqualTo("X");
  }

  @Test
  void tailCallsAndRecursionLimits() {
    // Only strict code has tail calls, so sloppy recursion this deep overflows the stack.
    assertThat(strict("function f(n){return n?g(n-1):1}function g(n){return f(n)} f(10000);"))
        .isEqualTo(1d);
    fails(
        "RangeError",
        () -> eval("function f(n){return n?g(n-1):1}function g(n){return f(n)} f(10000);"));
    assertThat(
            eval(
                "function fail(){throw 1}function f(){try{return fail()}catch(e){return e+1}}f();"))
        .isEqualTo(2d);
    assertThat(eval("function g(){return 1}function f(){try{return g()}finally{return 3}}f();"))
        .isEqualTo(3d);
    fails(
        "Cancelled",
        () ->
            Realm.builder()
                .stepCounting(StepCounting.EXACT)
                .budget(1000)
                .build()
                .run(Engine.compile("function f(){return f()} f()")));
  }

  @Test
  void dynamicImportsAndGlobalBindings() {
    var liveImports =
        Realm.builder()
            .modules(
                id ->
                    "globalThis.runs=(globalThis.runs||0)+1;export let x=1;globalThis.update=()=>++x;")
            .build();
    liveImports.run(
        Engine.compile(
            "let seen=false;Promise.all([import('counter'),import('counter')]).then(([a,b])=>{seen=a===b&&runs===1&&a.x===1&&update()===2&&b.x===2});",
            "entry"));
    liveImports.drainJobs();
    assertThat(liveImports.run(Engine.compile("seen;"))).isEqualTo(true);
    assertThat(eval("globalThis.added=1;added++;typeof added;")).isEqualTo("number");
    fails(
        "ReferenceError",
        () -> strict("globalThis.removed=1;delete globalThis.removed;removed=2;"));
    assertThat(eval("globalThis.removed=1;delete globalThis.removed;removed=2;globalThis.removed;"))
        .isEqualTo(2d);
    var importsRealm =
        Realm.builder().modules(id -> "export function toString(){return 'ok'}").build();
    importsRealm.run(
        Engine.compile("var seen;eval(\"import('value')\").then(m=>seen=String(m));", "main"));
    importsRealm.drainJobs();
    assertThat(importsRealm.run(Engine.compile("seen;"))).isEqualTo("ok");
    fails("SyntaxError", () -> Engine.compile("im" + (char) 92 + "u0070ort('file')"));
  }

  @Test
  void builtinSubclassesAndSloppyGlobals() {
    assertThat(eval("class W extends WeakRef{}let o={};new W(o).deref()===o;")).isEqualTo(true);
    assertThat(eval("class B extends ArrayBuffer{}new B(3).slice(1) instanceof B;"))
        .isEqualTo(true);
    assertThat(eval("class N extends Number{}new N(42).toExponential(2);")).isEqualTo("4.20e+1");
    assertThat(
            eval(
                "class G extends (function*(){}).constructor{}let g=new G('a','yield"
                    + " a*2');g(3).next().value;"))
        .isEqualTo(6d);
    assertThat(eval("#!js\nlet ࢏=3;࢏;")).isEqualTo(3d);
    fails("SyntaxError", () -> eval("({true});"));
    fails("SyntaxError", () -> eval("async (a=await=>0)=>0;"));
    fails("SyntaxError", () -> eval("do\nwhile(false)"));
    assertThat(eval("1 instanceof {[Symbol.hasInstance](x){return x===1}}")).isEqualTo(true);
    assertThat(eval("let Array; typeof globalThis.Array;")).isEqualTo("function");
    assertThat(
            eval(
                "var declared; Object.getOwnPropertyDescriptor(globalThis,'declared').configurable;"))
        .isEqualTo(false);
    assertThat(
            eval(
                "function F(){this.fn=()=>new.target} function G(){}"
                    + " Reflect.construct(F,[],G).fn()===G;"))
        .isEqualTo(true);
    assertThat(eval("function F(){this.t=eval('new.target')} new F().t===F;")).isEqualTo(true);
    fails("SyntaxError", () -> eval("for(let x=1 in {};false;){}"));
    assertThat(eval("for(let x=(1 in {});x;){} 1;")).isEqualTo(1d);
    assertThat(eval("let x={a:3,b(){return this.a}};(x?.b)?.();")).isEqualTo(3d);
    assertThat(eval("let x={set a(v){this.b=v}}, y={__proto__:x,f(){super.a=4}};y.f();y.b;"))
        .isEqualTo(4d);
    assertThat(strict("Object.defineProperty(Number.prototype,'n',{get(){return this}}); (2).n;"))
        .isEqualTo(2d);
    assertThat(
            eval("Object.defineProperty(Number.prototype,'n',{get(){return this}}); typeof (2).n;"))
        .isEqualTo("object");
    fails("TypeError", () -> strict("Math.PI=0;"));
    assertThat(eval("Math.PI=0;Math.PI;")).isEqualTo(Math.PI);
  }

  @Test
  void byteImportsAndIterationEdges() {
    String byteImport = "import data from 'bytes' with {type:'bytes'};";
    assertThat(
            new Realm()
                .runModule(
                    "main", id -> id.equals("main") ? byteImport + "export default data[0];" : "é")
                .get("default"))
        .isEqualTo(195d);
    for (String write :
        List.of("data[0]=0", "new DataView(data.buffer).setUint8(0,1)", "data.buffer.transfer()"))
      fails(
          "TypeError",
          () -> new Realm().runModule("main", id -> id.equals("main") ? byteImport + write : "a"));
    assertThat(eval("typeof Object.getPrototypeOf(async function*(){})")).isEqualTo("object");
    assertThat(eval("(s=>s[0])`\\01`")).isEqualTo(Engine.UNDEFINED);
    assertThat(eval("((a= `${/[)]/.source}`)=>a)()")).isEqualTo("[)]");
    assertThat(
            eval(
                "let item={done:false,get value(){throw 1}},it={[Symbol.iterator](){return"
                    + " this},next(){return item}};function* f(){yield* it} f().next()===item;"))
        .isEqualTo(true);
    assertThat(eval("let s='',obj={a:1,b:2};for(let k in obj){delete obj.b;s+=k} s;"))
        .isEqualTo("a");
    assertThat(eval("do{try{39}finally{break}}while(false)")).isEqualTo(Engine.UNDEFINED);
    fails("ReferenceError", () -> eval("switch(0){default:let x=1;} x;"));
    fails("ReferenceError", () -> strict("x=(globalThis.x=1);"));
    assertThat(eval("let x; x=(globalThis.x=1)+2;x;")).isEqualTo(3d);
  }

  @Test
  void sourceImportsAndAsyncModuleOrder() {
    assertThat(
            new Realm()
                .runModule(
                    "main",
                    new ModuleResolver() {
                      public boolean hasSourceObject(String id) {
                        return id.equals("opaque");
                      }

                      public String source(String id) {
                        if (!id.equals("main")) throw new AssertionError("Source import executed");
                        return "import source a from 'opaque'; import source b from 'opaque'; export"
                            + " default a===b;";
                      }
                    })
                .get("default"))
        .isEqualTo(true);
    var siblings =
        Map.of(
            "root",
            "import 'wait'; import 'sibling'; export default globalThis.log;",
            "wait",
            "globalThis.log='a';await 0;globalThis.log+='c';",
            "sibling",
            "globalThis.log+='b';");
    assertThat(new Realm().runModule("root", siblings::get).get("default")).isEqualTo("abc");
    var cycle =
        Map.of(
            "root",
            "import 'a'; import 'b';export default globalThis.log;",
            "a",
            "import 'leaf';await 1;globalThis.log+='a';",
            "leaf",
            "import 'a'; globalThis.log='';await 0;globalThis.log+='l';",
            "b",
            "import 'leaf';globalThis.log+='b';");
    assertThat(new Realm().runModule("root", cycle::get).get("default")).isEqualTo("lab");
  }

  @Test
  void scriptPropertiesAndTemporalRounding() {
    assertThat(eval("/^\\p{scx=Grek}+$/u.test('·')")).isEqualTo(true);
    assertThat(eval("/^\\p{Script=Greek}+$/u.test('·')")).isEqualTo(false);
    assertThat(eval("/[\\p{Script=Sidetic}]/u.test(String.fromCodePoint(0x10940))"))
        .isEqualTo(true);
    assertThat(eval("/\\p{General_Category=Letter}/u.test('λ')")).isEqualTo(true);
    fails("SyntaxError", () -> eval("/[a-\\p{Hex}]/u"));
    assertThat(eval("new Temporal.PlainDate(2020,5,23,'chinese').monthCode;")).isEqualTo("M04L");
    assertThat(eval("new Temporal.PlainDate(2023,3,23,'dangi').monthsInYear;")).isEqualTo(13d);
    assertThat(
            eval(
                "let d=Temporal.PlainDate.from('2021-01-31');d.until('2021-02-28',{largestUnit:'month'}).months;"))
        .isEqualTo(0d);
    assertThat(
            eval(
                "let d=Temporal.PlainDate.from('2021-01-01');d.until('2021-02-23',{smallestUnit:'month',roundingMode:'halfExpand'}).months;"))
        .isEqualTo(2d);
    assertThat(
            eval("Temporal.Duration.from('P45D').total({unit:'months',relativeTo:'2021-01-01'});"))
        .isEqualTo(1.5d);
    assertThat(
            eval(
                "Temporal.Duration.from('P1D').total({unit:'hours',relativeTo:'2021-03-14T00:00[America/New_York]'});"))
        .isEqualTo(23d);
    assertThat(eval("Temporal.Instant.from('1970-01-01T00+00:00:00.125').epochMilliseconds;"))
        .isEqualTo(-125d);
    assertThat(
            eval(
                "Temporal.PlainDate.from('2011-12-30').toLocaleString('en-US',{timeZone:'Pacific/Apia'});"))
        .isEqualTo("12/30/2011");
    assertThat(
            eval(
                "new Intl.DateTimeFormat('en-US',{year:'numeric',timeZone:'America/New_York'}).format(Temporal.Instant.from('1970-01-01T00Z'));"))
        .isEqualTo("1969");
  }

  @Test
  void iteratorZipAndFinalizationRegistry() {
    assertThat(
            eval("Iterator.zip([[1,2],['a']],{mode:'longest',padding:[0,'x']}).toArray().join();"))
        .isEqualTo("1,a,2,x");
    assertThat(eval("Iterator.zipKeyed({x:['a'],y:[2]}).map(v=>v.x+v.y).join();")).isEqualTo("a2");
    fails("TypeError", () -> eval("Iterator.zip([[1],[]],{mode:'strict'}).next();"));
    assertThat(eval("Iterator.from([1,2,3]).includes(3,2);")).isEqualTo(true);
    assertThat(
            eval(
                "let f=new FinalizationRegistry(()=>{}),"
                    + " token={};f.register({},null,token);f.register(Symbol(),1,token);[f.unregister(token),f.unregister(token)].join();"))
        .isEqualTo("true,false");
    fails("TypeError", () -> eval("let o={};new FinalizationRegistry(()=>{}).register(o,o);"));
    assertThat(
            eval("let m='abc'.matchAll(/./g);RegExp.prototype.exec=()=>['ok'];m.next().value[0];"))
        .isEqualTo("ok");
    assertThat(
            eval(
                "Object.getPrototypeOf(Object.getPrototypeOf(''[Symbol.iterator]()))===Iterator.prototype;"))
        .isEqualTo(true);
  }

  @Test
  void shadowRealmsAndIndirectEval() {
    assertThat(
            eval(
                "const r=new ShadowRealm();"
                    + " r.evaluate('globalThis.x=42');r.evaluate('f=>f(x)')(n=>n+1);"))
        .isEqualTo(43d);
    fails("TypeError", () -> eval("new ShadowRealm().evaluate('()=>({})')();"));
    fails("TypeError", () -> eval("new ShadowRealm().evaluate('o=>1')({});"));
    String shadowDeclaration =
        "const r=new ShadowRealm();r.evaluate('function f(){}');r.evaluate('typeof f');";
    assertThat(eval(shadowDeclaration)).isEqualTo("function");
    assertThat(strict(shadowDeclaration)).isEqualTo("undefined");
    assertThat(
            strict(
                "let ok=false;try{Function('eval=1')}catch(e){ok=SyntaxError.prototype.isPrototypeOf(e)}ok;"))
        .isEqualTo(true);
    fails("ReferenceError", () -> strict("(0,eval)('unboundName=2');"));
    fails("SyntaxError", () -> strict("Function('010');"));
    assertThat(eval("Function('return 010')();")).isEqualTo(8d);
    fails("SyntaxError", () -> eval("Function('for (x => 0 in 1;;) break;');"));
    fails("TypeError", () -> strict("delete 'abc'[0];"));
    assertThat(strict("(0,eval)('var hidden=1');typeof hidden;")).isEqualTo("undefined");
    assertThat(eval("(0,eval)('var hidden=1');typeof hidden;")).isEqualTo("number");
    fails("SyntaxError", () -> strict("new ShadowRealm().evaluate('var public=1');"));
    assertThat(
            eval(
                "let n=0;Iterator.from(new Proxy({next(){}},{getPrototypeOf(t){n++;return"
                    + " null;}}));n;"))
        .isEqualTo(1d);
    fails("SyntaxError", () -> strict("new ShadowRealm().evaluate('with({}){}');"));
    fails(
        "Cancelled",
        () ->
            Realm.builder()
                .stepCounting(StepCounting.EXACT)
                .budget(500)
                .build()
                .run(Engine.compile("new ShadowRealm().evaluate('while(true){}');")));
  }

  @Test
  void asyncArraysAndErrorStacks() {
    var asyncArray = new Realm();
    asyncArray.run(
        Engine.compile(
            "let result;Array.fromAsync([Promise.resolve(1),2],async(x,i)=>x+i).then(a=>result=a.join());"));
    asyncArray.drainJobs();
    assertThat(asyncArray.run(Engine.compile("result;"))).isEqualTo("1,3");
    // Without stack capture the stack is the heading only.
    assertThat(eval("function capture(){return new Error('test');}capture().stack;"))
        .isEqualTo("Error: test");
    assertThat(
            Realm.builder()
                .captureStack()
                .build()
                .run(
                    Engine.compile(
                        "function capture(){return new Error('test');}capture().stack;", "c.js")))
        .isEqualTo("Error: test\n    at capture (c.js:1:36)\n    at c.js:1:53");
    assertThat(eval("let e=new TypeError();e.stack='custom';e.stack;")).isEqualTo("custom");
    fails("TypeError", () -> eval("new Error().stack=3;"));
  }

  @Test
  void regExpGroupsFlagsAndSets() {
    assertThat(eval("let s=Symbol('a');Object(s)[Symbol.toPrimitive]()===s;")).isEqualTo(true);
    assertThat(eval("'ab'.replace(/(?<α>a)(?<β>b)/u,'$<β>$<α>');")).isEqualTo("ba");
    assertThat(eval("/(?<x>a)|(?<x>b)/.exec('b').groups.x;")).isEqualTo("b");
    assertThat(eval("/(?<=(b+))c/.exec('abbbc')[1];")).isEqualTo("bbb");
    assertThat(eval("/^(?:a|(b))+\\1$/.test('ba');")).isEqualTo(true);
    assertThat(eval("let r=/./; r.test('a'); r.exec('😀')[0].length;")).isEqualTo(1d);
    assertThat(eval("/[\\u0390]/iu.test('\\u1fd3');")).isEqualTo(true);
    assertThat(eval("/(a)/.test('bat');RegExp.$1;")).isEqualTo("a");
    assertThat(eval("let r=/a/; r.compile('b'); r.exec('abc')[0];")).isEqualTo("b");
    assertThat(eval("let r=/./gu; r.lastIndex=1; r.exec('😀').index;")).isEqualTo(0d);
    assertThat(eval("RegExp.escape('a-.');")).isEqualTo("\\x61\\x2d\\.");
    assertThat(eval("/[\\d-a]/.test('-');")).isEqualTo(true);
    assertThat(eval("/x$/.test('x\\n');")).isEqualTo(false);
    fails("SyntaxError", () -> eval("new RegExp('(?<x>a)(?:(?<x>b)|c)');"));
    assertThat(
            eval(
                "let a=new Uint8Array([1,2,3,4,5,6]);a.constructor={[Symbol.species]:function(n){return"
                    + " new Uint8Array(a.buffer,2,n);}};a.slice(0,4);a.join();"))
        .isEqualTo("1,2,1,2,1,2");
    assertThat(
            eval(
                "RegExp.prototype[Symbol.search].call({lastIndex:0,exec(){return {index:7}}},'abc');"))
        .isEqualTo(7d);
    assertThat(eval("/^[[a-z]--[aeiou]]+$/v.test('bcdf');")).isEqualTo(true);
    assertThat(eval("/^[^s]$/iv.test('ſ');")).isEqualTo(false);
    assertThat(eval("/[\\q{a|abc}]/v.exec('abc')[0];")).isEqualTo("abc");
    assertThat(eval("/^\\p{RGI_Emoji}$/v.test('👩‍🚀');")).isEqualTo(true);
    fails("SyntaxError", () -> eval("/[a&&b--c]/v;"));
  }

  @Test
  void temporalArithmetic() {
    assertThat(
            eval(
                "Temporal.Duration.from('PT1H59M59.9S').toString({fractionalSecondDigits:0,roundingMode:'ceil'});"))
        .isEqualTo("PT2H0S");
    assertThat(
            eval(
                "new Temporal.Instant(-1n).round({smallestUnit:'hour',roundingMode:'trunc'}).epochMilliseconds;"))
        .isEqualTo(-3600000d);
    assertThat(
            eval(
                "Temporal.Instant.from('1970-01-01T23:59:59.999999999+23:59:59.999999999').epochMilliseconds;"))
        .isEqualTo(0d);
    assertThat(
            eval(
                "Temporal.PlainDateTime.from('2021-01-01').toZonedDateTime('2021-08-19T17:30-07:00').timeZoneId;"))
        .isEqualTo("-07:00");
    fails("RangeError", () -> eval("Temporal.PlainTime.from('0229');"));
    fails("RangeError", () -> eval("new Temporal.PlainDate(2024,3,1,'İSO8601');"));
    fails("TypeError", () -> eval("Temporal.PlainDate.from({month:1,monthCode:'M02',day:1});"));
    assertThat(
            eval(
                "Temporal.PlainDate.from({year:5784,monthCode:'M05L',day:30,calendar:'hebrew'}).until({year:5785,monthCode:'M06',day:29,calendar:'hebrew'},{largestUnit:'year'}).toString();"))
        .isEqualTo("P12M29D");
  }

  @Test
  void jumpAcrossMethods() {
    // Exercise a jump spanning several generated methods in both directions.
    assertThat(eval("let total=0;while(total<200){" + "total=total+1;".repeat(100) + "}total;"))
        .isEqualTo(200d);
  }

  @Test
  void eagerCallsTakeFramesOnlyWhenNeeded() {
    var eager =
        Realm.builder()
            .stepCounting(StepCounting.EXACT)
            .budget(1000)
            .execution(ExecutionMode.EAGER)
            .build();
    var loop =
        eager.run(Engine.compile("(function(n){let i=0;while(i<10){n=n+i;i=i+1;}return n;});"));
    assertThat(eager.call(loop, 1)).isEqualTo(46d);
    assertThat(eager.call(loop, "x")).isEqualTo("x0123456789");
    // Only the call with a string needed a frame.
    assertThat(framed(eager)).isEqualTo(1L);
    var nestedCall = eager.run(Engine.compile("function twice(x){return x+x;} twice(3);"));
    assertThat(nestedCall).isEqualTo(6d);
    // The script's top level runs in baseline, where a call takes a frame.
    assertThat(framed(eager)).isEqualTo(2L);
  }

  @Test
  void literalObjectsStayLocal() {
    var literals =
        Realm.builder()
            .stepCounting(StepCounting.EXACT)
            .budget(1000)
            .execution(ExecutionMode.EAGER)
            .build();
    var local =
        literals.run(
            Engine.compile("(function(n){const a={x:n,y:3};const b=a;b.x=a.x+a.y;return a.x;});"));
    assertThat(literals.call(local, 4)).isEqualTo(7d);
    assertThat(framed(literals)).isEqualTo(0L);
    assertThat(literals.call(local, "a")).isEqualTo("a3");
    var missing = literals.run(Engine.compile("(function(n){const a={x:n};return a.y;});"));
    assertThat(literals.call(missing, 1)).isEqualTo(Engine.UNDEFINED);
    assertThat(framed(literals)).isEqualTo(1L);
    var early = literals.run(Engine.compile("(function(n){return x;let x=n;});"));
    fails("ReferenceError", () -> literals.call(early, 1));
    var constant = literals.run(Engine.compile("(function(n){const x=n;x=2;return x;});"));
    fails("TypeError", () -> literals.call(constant, 1));
  }

  @Test
  void propertyCachesFollowShapes() {
    var shapes = new Realm();
    var read = shapes.run(Engine.compile("(function(o){return o.x;});"));
    var obj = shapes.run(Engine.compile("let item={x:1,y:2};item;"));
    for (int k = 0; k < 4; k++) assertThat(shapes.call(read, obj)).isEqualTo(1d);
    assertThat(shapes.diagnostics().get("propertyCacheHits") > 0).isTrue();
    // Keep a separate guard per property read when reusing method references in one chunk.
    var pair = shapes.run(Engine.compile("(function(o){return o.x + o.y;});"));
    assertThat(shapes.call(pair, obj)).isEqualTo(3d);
    long hits = shapes.diagnostics().get("propertyCacheHits");
    assertThat(shapes.call(pair, obj)).isEqualTo(3d);
    assertThat(shapes.diagnostics().get("propertyCacheHits")).isEqualTo(hits + 2);
    shapes.run(Engine.compile("item.x=3;"));
    assertThat(shapes.call(pair, obj)).isEqualTo(5d);
    for (int k = 0; k < 4; k++) assertThat(shapes.call(read, obj)).isEqualTo(3d);
    var readY = shapes.run(Engine.compile("(function(o){return o.y;});"));
    assertThat(shapes.call(readY, obj)).isEqualTo(2d);
    assertThat(shapes.call(read, obj)).isEqualTo(3d);
    assertThat(shapes.call(read, shapes.run(Engine.compile("({y:0,x:9});")))).isEqualTo(9d);
    shapes.run(Engine.compile("delete item.x;"));
    assertThat(shapes.call(read, obj)).isEqualTo(Engine.UNDEFINED);
    shapes.run(Engine.compile("Object.defineProperty(item,'x',{get:function(){return 7;}});"));
    for (int k = 0; k < 5; k++) assertThat(shapes.call(read, obj)).isEqualTo(7d);
  }

  @Test
  void hotFunctionsSpecialize() {
    var hot = new Realm();
    var square = hot.run(Engine.compile("(function(x){return x*x;});"));
    // The 64th call specializes the function, and later calls need no frame.
    for (int k = 0; k < 64; k++) assertThat(hot.call(square, 3)).isEqualTo(9d);
    assertThat(framed(hot)).isEqualTo(64L);
    assertThat(hot.call(square, 3)).isEqualTo(9d);
    assertThat(framed(hot)).isEqualTo(64L);
  }

  @Test
  void eagerComparisonsMatchBaseline() {
    var eager =
        Realm.builder()
            .stepCounting(StepCounting.EXACT)
            .budget(1000)
            .execution(ExecutionMode.EAGER)
            .build();
    for (String op : List.of("+", "-", "*", "/", "%", "<", "<=", ">", ">=")) {
      var js = Engine.compile("(function(x,y){return x" + op + "y;});");
      var base =
          Realm.builder()
              .stepCounting(StepCounting.EXACT)
              .budget(1000)
              .execution(ExecutionMode.BASELINE)
              .build();
      var ref = base.run(js);
      var fast = eager.run(js);
      long before = framed(eager);
      for (double x : new double[] {0d, -0d, Double.NaN, Double.POSITIVE_INFINITY, -2.5})
        assertThat(eager.call(fast, x, 0)).isEqualTo(base.call(ref, x, 0));
      assertThat(framed(eager)).isEqualTo(before);
    }
  }

  @Test
  void eagerLoopsHonourBudget() {
    var limited =
        Realm.builder()
            .stepCounting(StepCounting.EXACT)
            .budget(50)
            .execution(ExecutionMode.EAGER)
            .build();
    var slow = limited.run(Engine.compile("(function(n){while(n<100){n=n+1;}return n;});"));
    fails("Cancelled", () -> limited.call(slow, 0));
  }

  @Test
  void closuresStayInTheirRealm() {
    var script =
        Engine.compile(
            """
            function counter(n) {return function () { n = n + 1; return n; };}
            const next = counter(40);
            record(next()); record(next()); next;
            """);
    for (int i = 0; i < 2; i++) {
      var r = new Realm();
      var log = new ArrayList<Object>();
      r.function(
          "record",
          (context, a) -> {
            log.add(a.get(0));
            return Engine.UNDEFINED;
          });
      var next = r.run(script);
      assertThat(log).isEqualTo(List.of(41d, 42d));
      assertThat(r.call(next)).isEqualTo(43d);
      fails("TypeError", () -> new Realm().call(next));
    }
  }

  @Test
  void objectLiteralsAndAccessors() {
    assertThat(eval("const base={read(){return this.x;}};const o={__proto__:base,x:42};o.read();"))
        .isEqualTo(42d);
    assertThat(eval("const base={x:7};const o={__proto__:base};o.x=8;base.x;")).isEqualTo(7d);
    assertThat(eval("const o={x:null};o.x;")).isNull();
    assertThat(eval("const o={};o.y;")).isEqualTo(Engine.UNDEFINED);
    assertThat(eval("const x=3;const a={x};const b={a};b.a.x;")).isEqualTo(3d);
    assertThat(eval("({})===({});")).isEqualTo(false);
    fails("SyntaxError", () -> eval("({__proto__:null,__proto__:null});"));
    assertThat(
            eval(
                """
            const base={set x(n){this.n=n;return 100;},get x(){return this.n;}};
            const o={__proto__:base};
            const assigned=o.x=4;
            o.x+assigned+1;
            """))
        .isEqualTo(9d);
    assertThat(eval("const p={set x(v){this.n=v;}};const o={__proto__:p,x:3};o.x;")).isEqualTo(3d);
    fails("SyntaxError", () -> eval("({get x(a){}});"));
    var nested = new Realm();
    nested.function("reenter", (context, a) -> nested.call(a.get(0)));
    assertThat(
            nested.run(
                Engine.compile("const o={get x(){return reenter(function(){return 42;});}};o.x;")))
        .isEqualTo(42d);
  }

  @Test
  void declarationsArraysAndSymbols() {
    assertThat(eval("x; if(false){var x=2;}")).isEqualTo(Engine.UNDEFINED);
    assertThat(eval("var x=1,y=2;var x;x+y;")).isEqualTo(3d);
    assertThat(eval("function f(x){var x;{var y=2;}return x+y;}f(3);")).isEqualTo(5d);
    assertThat(eval("let x=3,y=4; x+y;")).isEqualTo(7d);
    fails("SyntaxError", () -> eval("let x;{var x;}"));
    assertThat(eval("[1,,3,,].length;")).isEqualTo(4d);
    assertThat(eval("[,][0];")).isEqualTo(Engine.UNDEFINED);
    assertThat(eval("const a=[];a[7]=2;a.length;")).isEqualTo(8d);
    assertThat(eval("const a=[1,2];a.length=1;a[1];")).isEqualTo(Engine.UNDEFINED);
    assertThat(eval("const a=[];a['01']=2;a.length;")).isEqualTo(0d);
    assertThat(eval("const o={n:12, f(){return this.n;}};o['f']();")).isEqualTo(12d);
    assertThat(eval("'abc'[1];")).isEqualTo("b");
    fails("RangeError", () -> eval("const a=[];a.length=-1;"));
    assertThat(eval("'a'.padStart(4,'xy');")).isEqualTo("xyxa");
    assertThat(eval("'a'.padEnd(3);")).isEqualTo("a  ");
    assertThat(eval("'abc'.padStart(1,Symbol());")).isEqualTo("abc");
    fails("TypeError", () -> eval("'abc'.padEnd(10,Symbol());"));
    assertThat(eval("Symbol('a')===Symbol('a');")).isEqualTo(false);
    assertThat(eval("const o={}, s=Symbol();o[s]=42;o[s];")).isEqualTo(42d);
    assertThat(eval("const o={};o[Symbol()]=1;o[Symbol()];")).isEqualTo(Engine.UNDEFINED);
    assertThat(eval("function f(x){{let x=3;{{x=x+1;}}}return x;} f(6);")).isEqualTo(6d);
  }

  @Test
  void loopClosuresAndTryFinally() {
    assertThat(
            eval(
                "let i=0;const a=[];while(i<3){let j=i;a[i]=function(){return"
                    + " j;};i=i+1;}a[0]()+a[1]()+a[2]();"))
        .isEqualTo(3d);
    assertThat(eval("function f(){try{return 7;}finally{return 8;}}f();")).isEqualTo(8d);
    assertThat(eval("let n=0;function f(){try{return 40;}finally{n=2;}} f()+n;")).isEqualTo(42d);
    assertThat(eval("function f(){try{throw 42;}finally{1;}}try{f();}catch(x){x+1;}"))
        .isEqualTo(43d);
    assertThat(eval("try{missing;}catch(e){e.name;}")).isEqualTo("ReferenceError");
    assertThat(eval("try{throw null;}catch(e){e;}")).isNull();
    assertThat(eval("try{try{throw 1;}catch(e){throw e+1;}finally{throw 4;}}catch(e){e;}"))
        .isEqualTo(4d);
    assertThat(eval("function f(){try{try{return 6;}finally{1;}}finally{2;}}f();")).isEqualTo(6d);
    fails(
        "Cancelled",
        () ->
            Realm.builder()
                .stepCounting(StepCounting.EXACT)
                .budget(60)
                .build()
                .run(Engine.compile("try{while(true){}}catch(e){1;}")));
    fails("SyntaxError", () -> eval("throw\n1;"));
  }

  @Test
  void typeofInstanceofAndCaller() {
    assertThat(eval("typeof absent;")).isEqualTo("undefined");
    assertThat(eval("typeof null;")).isEqualTo("object");
    assertThat(eval("typeof Symbol();")).isEqualTo("symbol");
    fails("ReferenceError", () -> eval("typeof x;let x;"));
    fails("ReferenceError", () -> eval("typeof absent.x;"));
    assertThat(eval("let i=0;void (i=1);i;")).isEqualTo(1d);
    assertThat(eval("0||1&&7;")).isEqualTo(7d);
    assertThat(eval("0&&missing();")).isEqualTo(0d);
    assertThat(eval("true?false?2:3:missing();")).isEqualTo(3d);
    assertThat(
            eval(
                "function C(n){this.n=n;return 0;} C.prototype.get=function(){return this.n;};new"
                    + " C(42).get();"))
        .isEqualTo(42d);
    assertThat(eval("function C(){}const c=new C; c instanceof C && c.constructor===C;"))
        .isEqualTo(true);
    assertThat(eval("function C(){return {};}new C() instanceof C;")).isEqualTo(false);
    assertThat(eval("function C(){}const c=new C;C.prototype={};c instanceof C;")).isEqualTo(false);
    fails("TypeError", () -> eval("({}) instanceof 1;"));
    fails("TypeError", () -> eval("'use strict';function f(){}f.caller;"));
    fails("TypeError", () -> eval("function f(){}f.arguments=42;"));
    assertThat(eval("const o={caller:42};o.caller;")).isEqualTo(42d);
    fails(
        "TypeError",
        () -> strict("function f(){return f.caller;}function g(){return f();}g()===g;"));
    fails(
        "TypeError",
        () -> strict("function f(){return f.caller;}function g(){'use strict';return f();}g();"));
    assertThat(eval("function f(){return f.caller;}function g(){return f();}g()===g;"))
        .isEqualTo(true);
    assertThat(eval("function f(){return f.caller;}f();")).isNull();
  }

  @Test
  void switchStatements() {
    assertThat(eval("let total=0;for(var i=0;i<10;i++){total+=i;}total;")).isEqualTo(45d);
    assertThat(eval("let n=0;switch(1){case 1:n+=1;case missing():n+=2;break;default:n=9;}n;"))
        .isEqualTo(3d);
    assertThat(eval("let n=0;switch(5){case 1:n=1;break;default:n=4;break;case 2:n=2;}n;"))
        .isEqualTo(4d);
    assertThat(eval("let n=0;a:{switch(1){case 1:n=1;break a;}n=2;}n;")).isEqualTo(1d);
    assertThat(eval("let n=0;switch(1){case 1:n=3;break\ncase 2:n=4}n;")).isEqualTo(3d);
    assertThat(eval("let n=0;switch(1){case 1:n=5;break\ndefault:n=6}n;")).isEqualTo(5d);
    assertThat(eval("let n=0;for(const x of [1,2]){switch(x){case 1:continue\ncase 2:n+=x}}n;"))
        .isEqualTo(2d);
    assertThat(eval("function f(){switch(1){case 1:return 7\ncase 2:return 8}}f();")).isEqualTo(7d);
    fails("SyntaxError", () -> Engine.compile("switch(1){case 1:break 2;}"));
    assertThat(eval("let i='1';i++;")).isEqualTo(1d);
  }

  @Test
  void hostCallArgumentConversion() {
    var owner = new Realm();
    var identity = owner.run(Engine.compile("(function(x){return x;});"));
    Object[] supplied = {123};
    assertThat(owner.call(identity, supplied)).isEqualTo(123d);
    assertThat(supplied[0]).isEqualTo(123);
    for (int n : new int[] {-1, 0, 1, 255, 256, Integer.MAX_VALUE})
      assertThat(owner.call(identity, n)).isEqualTo((double) n);
    assertThat(owner.call(identity, -0d)).isEqualTo(-0d);
    assertThat(owner.call(identity)).isEqualTo(Engine.UNDEFINED);
    assertThatThrownBy(() -> owner.call(identity, 1, eval("({});")))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void stringEscapesAndCodePoints() {
    assertThat(eval("'\\x61\\u{1F600}'")).isEqualTo("a😀");
    assertThat(eval("'\\u0041'")).isEqualTo("A");
    fails("SyntaxError", () -> eval("'\\u{}'"));
    assertThat(eval("const a=0x20\nconst b=0b1010\na+b")).isEqualTo(42d);
    assertThat(eval("function f(){return /*\\n*/ 1;}f();".replace("\\n", "\n")))
        .isEqualTo(Engine.UNDEFINED);
    assertThat(eval("1\n+2")).isEqualTo(3d);
    assertThat(eval("String.fromCodePoint(0x1F600);")).isEqualTo("😀");
    assertThat(eval("'😀'.codePointAt(0);")).isEqualTo(128512d);
    assertThat(eval("'😀'.charCodeAt(0);")).isEqualTo(55357d);
    assertThat(eval("String.fromCharCode(65536+97);")).isEqualTo("a");
    assertThat(eval("'abcd'.slice(1,-1);")).isEqualTo("bc");
    assertThat(eval("'abc'.at(-1);")).isEqualTo("c");
    fails("RangeError", () -> eval("String.fromCodePoint(0x110000);"));
  }

  @Test
  void generatorProtocol() {
    assertThat(
            eval(
                """
            function* f(){try{yield 1;}finally{yield 2;}}
            const it=f();
            const first=it.next(),cleanup=it.return(39),last=it.next();
            first.value+cleanup.value+last.value;
            """))
        .isEqualTo(42d);
    assertThat(
            eval(
                "function* f(){const x=yield 1;return x+1;}const it=f();it.next();it.next(12).value;"))
        .isEqualTo(13d);
    assertThat(
            eval(
                "function* f(){try{yield 1;}catch(x){return x;}} const"
                    + " it=f();it.next();it.throw(3).value;"))
        .isEqualTo(3d);
    assertThat(eval("function* f(){yield 2;}const it=f();it.return(42);it.next().done;"))
        .isEqualTo(true);
    fails("TypeError", () -> eval("function* f(){it.next();} const it=f();it.next();"));
  }

  @Test
  void promiseJobsRunInOrder() {
    var jobs = new Realm();
    List<Object> events = new ArrayList<>();
    jobs.function(
        "note",
        (context, a) -> {
          events.add(a.get(0));
          return Engine.UNDEFINED;
        });
    jobs.run(
        Engine.compile(
            """
            async function task(){note(1);try{await Promise.reject(3);}catch(e){note(e);}finally{await 5;note(5);}return 6;}
            task().then(note);
            new Promise(function(resolve,reject){resolve(4);reject(7);}).then(note);
            note(2);
            """));
    assertThat(events).isEqualTo(List.of(1d, 2d));
    jobs.drainJobs();
    assertThat(events).isEqualTo(List.of(1d, 2d, 3d, 4d, 5d, 6d));
    jobs.run(Engine.compile("const next=async x=>await x+1;next(6).then(note);"));
    jobs.drainJobs();
    assertThat(events.getLast()).isEqualTo(7d);
  }

  @Test
  void promiseStaticsAndSubclasses() {
    assertThat(eval("const p=Promise.resolve(4);Promise.try(()=>p)===p;")).isEqualTo(true);
    assertThat(eval("class P extends Promise {} P.resolve().then() instanceof P;")).isEqualTo(true);
    var reactions = new Realm();
    reactions.run(
        Engine.compile(
            "let seen=false;Promise.allSettled(false).catch(e=>{seen=Object.getPrototypeOf(e)===TypeError.prototype});"));
    reactions.drainJobs();
    assertThat(reactions.run(Engine.compile("seen;"))).isEqualTo(true);
  }

  @Test
  void argumentsThisAndGlobalsByMode() {
    assertThat(strict("function f(a){arguments[0]=3;return a;}f(1);")).isEqualTo(1d);
    assertThat(strict("function f(a){a=2;return arguments[0];}f(1);")).isEqualTo(1d);
    assertThat(eval("function f(a){'use strict';a=2;return arguments[0];}f(1);")).isEqualTo(1d);
    assertThat(eval("function f(){return arguments.length;}f(1,2);")).isEqualTo(2d);
    assertThat(strict("function f(){return this;}f();")).isEqualTo(Engine.UNDEFINED);
    assertThat(eval("function f(){return this;}f()===globalThis;")).isEqualTo(true);
    assertThat(eval("function f(){'use strict';return this;}f();")).isEqualTo(Engine.UNDEFINED);
    assertThat(eval("var x=2;globalThis.x=4;x;")).isEqualTo(4d);
    assertThat(eval("let x=3;globalThis.x;")).isEqualTo(Engine.UNDEFINED);
    fails("TypeError", () -> strict("this.undefined=42;this.undefined;"));
    assertThat(eval("this.undefined=42;this.undefined;")).isEqualTo(Engine.UNDEFINED);
    fails("TypeError", () -> eval("'use strict';this.Infinity=42;"));
  }

  @Test
  void moduleCyclesAndLiveBindings() {
    var graph =
        Map.of(
            "a", "import {bump} from 'b';export let n=41;bump();export function inc(){n=n+1;}",
            "b", "import {inc} from 'a';export function bump(){inc();}");
    assertThat(new Realm().runModule("a", graph::get).get("n")).isEqualTo(42d);
    assertThat(
            new Realm()
                .runModule(
                    "a", id -> "import * as ns from 'a';export let x=41;x++;export const y=ns.x;")
                .get("y"))
        .isEqualTo(42d);
    fails(
        "ReferenceError",
        () -> new Realm().runModule("a", id -> "import * as ns from 'a';ns.x;export let x=1;"));
    var graph2 = Map.of("a", "import {x as y} from 'b'; y=3;", "b", "export let x=1;");
    fails("TypeError", () -> new Realm().runModule("a", graph2::get));
    fails(
        "ResolutionError", () -> new Realm().runModule("a", Map.of("a", "import 'missing';")::get));
  }

  @Test
  void arrayCallbacksAndArrowFunctions() {
    assertThat(eval("[1,,3].map(function(x){return x*2;}).join();")).isEqualTo("2,,6");
    assertThat(eval("0 in new Array(3).slice();")).isEqualTo(false);
    assertThat(eval("[,].includes(undefined);")).isEqualTo(true);
    assertThat(eval("[,].indexOf(undefined);")).isEqualTo(-1d);
    assertThat(eval("[1,2,3].reduce(function(a,b){return a+b;});")).isEqualTo(6d);
    // reduce gives what its callback returns, not a typed array.
    assertThat(eval("Array.isArray(new Int8Array([1,2]).reduce((a,b)=>a.concat(b),[]));"))
        .isEqualTo(true);
    // A deleted function length leaves no implicit attributes for a later property.
    assertThat(
            eval(
                "const g=function(a){};delete g.length;delete Function.prototype.length;g.length=13;"
                    + "const d=Object.getOwnPropertyDescriptor(g,'length');"
                    + "[d.writable,d.enumerable,d.value].join();"))
        .isEqualTo("true,true,13");
    assertThat(eval("const a=[1];a.push(2,3);a.pop();")).isEqualTo(3d);
    assertThat(eval("[1].map(function(x){return x+this.n;},{n:1})[0];")).isEqualTo(2d);
    fails(
        "Cancelled",
        () ->
            Realm.builder()
                .stepCounting(StepCounting.EXACT)
                .budget(100)
                .build()
                .run(Engine.compile("new Array(1000).indexOf(0);")));
    assertThat(
            eval(
                "let calls=0;const"
                    + " a=[1];a.constructor=null;try{a.map(function(){calls++;});}catch(e){}calls;"))
        .isEqualTo(0d);
    assertThat(eval("const a=[1];a.constructor=undefined;a.slice()[0];")).isEqualTo(1d);
    assertThat(eval("[1,2,3].reduce((a,b)=>a+b);")).isEqualTo(6d);
    assertThat(eval("const o={n:40,f(){return ()=>this.n+arguments[0];}};const fn=o.f(2);fn();"))
        .isEqualTo(42d);
    assertThat(eval("const fn=a=>b=>{return a+b;};fn(2)(3);")).isEqualTo(5d);
    fails("TypeError", () -> eval("const f=()=>1;new f();"));
  }

  @Test
  void mathAndNumberFunctions() {
    assertThat(eval("Math.round(-0.5);")).isEqualTo(-0d);
    assertThat(eval("Math.min(0,-0);")).isEqualTo(-0d);
    assertThat(eval("Math.imul(0xFFFFFFFF,2);")).isEqualTo(-2d);
    assertThat(eval("Math.clz32(4294967296);")).isEqualTo(32d);
    fails("ReferenceError", () -> eval("async\np => {};"));
    assertThat(eval("let f=x /* comment */ => x+1; f(2);")).isEqualTo(3d);
    assertThat(eval("Math.sumPrecise([1e30,1,-1e30]);")).isEqualTo(1d);
    assertThat(eval("Math.sumPrecise([-0]);")).isEqualTo(-0d);
    assertThat(eval("Math.acosh(1);")).isEqualTo(0d);
    assertThat(eval("new Map().keys().next===new Map().values().next;")).isEqualTo(true);
    assertThat(eval("class S extends Set {} new S().union(new Set()) instanceof S;"))
        .isEqualTo(false);
    assertThat(eval("Math.hypot(3,4);")).isEqualTo(5d);
    assertThat(eval("Math.f16round(1.00048828125);")).isEqualTo(1d);
    assertThat(eval("Number.isFinite('1');")).isEqualTo(false);
    assertThat(eval("Number.isNaN(Number('13f'));")).isEqualTo(true);
    assertThat(eval("Number('0x10');")).isEqualTo(16d);
  }

  @Test
  void forInOrderAndPropertyDescriptors() {
    assertThat(
            eval(
                "const p={b:2};const o={__proto__:p,a:1,'2':0,'1':1};let s='';for(var k in"
                    + " o){s+=k;}s;"))
        .isEqualTo("12ab");
    assertThat(eval("let n=0;while(true){let x=n++;if(x<2)continue;break;}n;")).isEqualTo(3d);
    assertThat(eval("const a=[1,2];delete a[1];a.length;")).isEqualTo(2d);
    assertThat(eval("const a={x:1};delete a.x;'x' in a;")).isEqualTo(false);
    assertThat(eval("const o={b:1};Object.defineProperty(o,'a',{value:3});Object.keys(o).join();"))
        .isEqualTo("b");
    fails(
        "TypeError", () -> strict("const o={};Object.defineProperty(o,'x',{value:3});o.x=4;o.x;"));
    fails(
        "TypeError", () -> strict("const o={};Object.defineProperty(o,'x',{value:3});delete o.x;"));
    assertThat(eval("const o={};Object.defineProperty(o,'x',{value:3});o.x=4;delete o.x;o.x;"))
        .isEqualTo(3d);
    assertThat(eval("function f(a,b){}const bound=f.bind(null,0);bound.name+':'+bound.length;"))
        .isEqualTo("bound f:1");
    assertThat(eval("function C(){}const b=C.bind(null);new b instanceof b;")).isEqualTo(true);
  }

  @Test
  void boundFunctionsAndConversions() {
    assertThat(
            eval(
                "class Base{} let C=Base;for(let i=0;i<100;i++) C=class extends"
                    + " C{constructor(){super()}};new C instanceof Base;"))
        .isEqualTo(true);
    fails(
        "TypeError",
        () ->
            eval(
                "let obj=Object.defineProperty({},'p',{value:1});Reflect.defineProperty(new"
                    + " Proxy(obj,{defineProperty(){return true}}),'p',{value:2});"));
    assertThat(eval("function f(a){return this.n+a;} f.bind({n:40})(2);")).isEqualTo(42d);
    assertThat(eval("const o={valueOf(){return 41;}};o+1;")).isEqualTo(42d);
    assertThat(eval("String({toString(){return 'yes';}});")).isEqualTo("yes");
    fails("TypeError", () -> eval("String(Object.create(null));"));
    fails("TypeError", () -> eval("Promise.resolve.call(1,0);"));
    fails(
        "TypeError",
        () -> eval("function C(){Object.preventExtensions(this);}Array.of.call(C,1);"));
    assertThat(
            eval(
                "let count=0;const n={valueOf(){count++;return"
                    + " 0;}};[].includes(1,n);[].indexOf(1,n);count;"))
        .isEqualTo(0d);
  }

  @Test
  void directAndIndirectEval() {
    assertThat(eval("function f(x){eval('var y=2;x=x+y');return x;}f(40);")).isEqualTo(42d);
    assertThat(eval("function f(x){return eval('arguments[0]');}f(3);")).isEqualTo(3d);
    assertThat(eval("function f(){'use strict';eval('var x=1');return typeof x;}f();"))
        .isEqualTo("undefined");
    assertThat(
            eval("const x=2;function f(){const x=4;const indirect=eval;return indirect('x');}f();"))
        .isEqualTo(2d);
    fails("SyntaxError", () -> strict("function f(eval){return eval(3);} f(x=>x+1);"));
    assertThat(eval("function f(eval){return eval(3);} f(x=>x+1);")).isEqualTo(4d);
    assertThat(strict("Object.preventExtensions(this);eval('var newGlobal');typeof newGlobal;"))
        .isEqualTo("undefined");
    fails("TypeError", () -> eval("Object.preventExtensions(this);eval('var newGlobal');"));
    assertThat(strict("function f(){eval('var x=1');return typeof x;}f();")).isEqualTo("undefined");
    fails("SyntaxError", () -> strict("with({}){}"));
    fails("SyntaxError", () -> strict("delete x;"));
    assertThat(eval("delete x;")).isEqualTo(true);
    fails("SyntaxError", () -> strict("function f(a,a){}"));
    assertThat(eval("function f(a,a){return a;}f(1,2);")).isEqualTo(2d);
    fails("SyntaxError", () -> strict("Function('with({}){}');"));
    assertThat(eval("let n=-1;n>>>=32;n;")).isEqualTo(4294967295d);
    assertThat(eval("2<<1+2;")).isEqualTo(16d);
    assertThat(eval("~NaN;")).isEqualTo(-1d);
    fails("SyntaxError", () -> strict("var eval=x=>x+1;eval(3);"));
    fails("ReferenceError", () -> eval("eval('missing <<= 1');"));
    assertThat(eval("Object.keys(globalThis).includes('eval');")).isEqualTo(false);
  }

  @Test
  void classesAndLexicalScope() {
    assertThat(
            eval(
                "class C{constructor(n){this.x=n;}get value(){return this.x;}static of(n){return new"
                    + " C(n);}} C.of(42).value;"))
        .isEqualTo(42d);
    assertThat(eval("const C=class Inner{self(){return Inner;}};new C().self()===C;"))
        .isEqualTo(true);
    assertThat(eval("class C{f(){return this;}}const f=C.prototype.f;f();"))
        .isEqualTo(Engine.UNDEFINED);
    fails("TypeError", () -> eval("class C{} C();"));
    fails("ReferenceError", () -> eval("eval('typeof C; class C {}');"));
    fails("SyntaxError", () -> eval("class C{constructor(){} constructor(){}}"));
    assertThat(eval("function f(a){let x=a;a=2;return a+x;}f(3);")).isEqualTo(5d);
    assertThat(eval("function f(){let x=null;return x;}f();")).isNull();
    fails("ReferenceError", () -> eval("function f(){return x;let x=2;}f();"));
    fails("ReferenceError", () -> eval("function f(){x=1;let x;}f();"));
    fails("TypeError", () -> eval("function f(){const x=1;x=2;}f();"));
  }

  @Test
  void equalityNumbersAndBigInts() {
    assertThat(eval("null==undefined && null!=0 && true=='1' && false=='';")).isEqualTo(true);
    assertThat(eval("const x={valueOf(){return 42;}};x==42&&42==x&&x!='41';")).isEqualTo(true);
    assertThat(eval("let hits=0;const x={valueOf(){hits++;}};x==null;x=={};hits;")).isEqualTo(0d);
    assertThat(eval("NaN!=NaN&&0==-0&&'01'!='1'&&Symbol()!=false;")).isEqualTo(true);
    assertThat(eval("-0+-0;")).isEqualTo(-0d);
    assertThat(eval("1+-1;")).isEqualTo(0d);
    assertThat(eval("254+1;")).isEqualTo(255d);
    assertThat(eval("255+1;")).isEqualTo(256d);
    assertThat(eval("0.125+0.125;")).isEqualTo(0.25d);
    assertThat(eval("Infinity+-Infinity;")).isEqualTo(Double.NaN);
    assertThat(eval("9007199254740993n>9007199254740992 && 9007199254740993n!='9007199254740992';"))
        .isEqualTo(true);
    assertThat(eval("BigInt('0xff')===255n&&BigInt.asIntN(8,255n)===-1n;")).isEqualTo(true);
    assertThat(eval("!0n && 1n==true && 0n!=null;")).isEqualTo(true);
    assertThat(eval("(1n<<64n).toString(16);")).isEqualTo("10000000000000000");
    assertThat(eval("-7n/3n===-2n&&-7n%3n===-1n;")).isEqualTo(true);
    fails("TypeError", () -> eval("1n+1;"));
    fails("RangeError", () -> eval("1n/0n;"));
    fails("RangeError", () -> eval("1n<<99999999999n;"));
    assertThat(eval("2**3**2;")).isEqualTo(512d);
    assertThat(eval("2**-2;")).isEqualTo(0.25d);
    fails("SyntaxError", () -> eval("-2**2;"));
    assertThat(eval("let n=2n;n**=10n;n===1024n;")).isEqualTo(true);
    fails("RangeError", () -> eval("2n**(-1n);"));
    assertThat(eval("let n=1n; n++===1n && ++n===3n;")).isEqualTo(true);
    assertThat(eval("const o={x:2};o.x++ + o.x;")).isEqualTo(5d);
    assertThat(eval("let hits=0;const o={x:1};o[(hits=hits+1)]++;hits;")).isEqualTo(1d);
  }

  @Test
  void logicalAssignmentAndOptionalChaining() {
    assertThat(
            eval(
                "function f(n){let i=0;while(i<n){i++;if(i<3)continue;if(i===8)break;}return"
                    + " i;}f(12);"))
        .isEqualTo(8d);
    assertThat(eval("function f(n){while(n<4){n++;}if(n>4)return 0;return n;}f(2);")).isEqualTo(4d);
    assertThat(eval("function f(n){if(n){n+1;}} f(true);")).isEqualTo(Engine.UNDEFINED);
    assertThat(eval("null??undefined??0??missing();")).isEqualTo(0d);
    assertThat(eval("const x=1;x||=missing();")).isEqualTo(1d);
    assertThat(eval("function f(x){x??=4;return x;}f(null);")).isEqualTo(4d);
    assertThat(eval("let n=2;n&&=n+1;n;")).isEqualTo(3d);
    assertThat(
            eval(
                "let hits=0;const o={get x(){hits++;return null;},set x(v){hits+=v;}};o.x??=11;hits;"))
        .isEqualTo(12d);
    assertThat(eval("const a=[2];let i=0;a[i++]**=2;a[0];")).isEqualTo(4d);
    fails("SyntaxError", () -> eval("1??2&&3;"));
    fails("SyntaxError", () -> eval("1||2??3;"));
    assertThat(eval("let n=0;null?.[n++].x(n++);n;")).isEqualTo(0d);
    assertThat(eval("const o={x:42,f(){return this.x;}};o?.f?.();")).isEqualTo(42d);
    assertThat(eval("delete null?.x;")).isEqualTo(true);
    assertThat(eval("function f(a){return a?.b.c;} f(null);")).isEqualTo(Engine.UNDEFINED);
    fails("TypeError", () -> eval("(null?.a).b;"));
    fails("SyntaxError", () -> eval("const o={};o?.x=2;"));
    fails("SyntaxError", () -> eval("const o={};++o?.x;"));
    assertThat(eval("true?.5:0;")).isEqualTo(0.5d);
  }

  @Test
  void blocksRecursionAndDeclarationErrors() {
    assertThat(eval("let n=0; while(n<10){ n=n+1; } n;")).isEqualTo(10d);
    assertThat(eval("let x=7; {let x=3;} x;")).isEqualTo(7d);
    assertThat(eval("{1+2;}")).isEqualTo(3d);
    assertThat(eval("function f(){ 42; } f();")).isEqualTo(Engine.UNDEFINED);
    assertThat(eval("f(6); function f(n){ if(n<2)return 1; return n*f(n-1); }")).isEqualTo(720d);
    assertThat(eval("function f(n){if(n===0)return n; return f(n-1);} f(2000);")).isEqualTo(0d);
    assertThat(eval("'ok'+(1+2);")).isEqualTo("ok3");
    assertThat(eval("NaN===NaN;")).isEqualTo(false);
    assertThat(eval("-0===0;")).isEqualTo(true);
    fails("SyntaxError", () -> eval("const x;"));
    fails("SyntaxError", () -> eval("let y; let y;"));
    fails("SyntaxError", () -> eval("return 3;"));
    fails("ReferenceError", () -> eval("let x=x;"));
    fails("TypeError", () -> eval("const x=1;x=2;"));
  }

  @Test
  void hostErrorsAndBudgetCancellation() {
    var r = Realm.builder().stepCounting(StepCounting.EXACT).budget(100).build();
    r.function(
        "bad",
        (context, a) -> {
          throw new IllegalStateException();
        });
    fails("Error", () -> r.run(Engine.compile("bad();")));
    r.function("again", (context, a) -> r.call(a.get(0)));
    fails("Cancelled", () -> r.run(Engine.compile("function f(){again(f);} f();")));
    fails("Cancelled", () -> r.run(Engine.compile("42;")));
    fails(
        "Cancelled",
        () ->
            Realm.builder()
                .stepCounting(StepCounting.EXACT)
                .budget(50)
                .build()
                .run(Engine.compile("while(true){}")));
  }

  @Test
  void orderExampleCallsHost() throws Exception {
    var orders = new Realm();
    List<Object> ids = new ArrayList<>();
    orders.function(
        "price",
        (context, a) -> {
          ids.add(a.get(0));
          return price((double) a.get(0));
        });
    var fn = orders.run(Engine.compile(Files.readString(Path.of("examples/order.js"))));
    assertThat(orders.call(fn, 0, 1)).isEqualTo(25d);
    assertThat(orders.call(fn, 0, 4)).isEqualTo(90d);
    assertThat(orders.call(fn, 1, 3)).isEqualTo(108d);
    fails("Error", () -> orders.call(fn, 2, 1));
    assertThat(ids).isEqualTo(List.of(0d, 0d, 1d, 2d));
  }

  // A pattern that can only match at the input start, at a line start or at one character is not
  // tried anywhere else, so a search of a long input costs steps for the places it can match.
  // A search everywhere would take a step per position and use all of this budget.
  @Test
  void anchoredSearches() {
    var realm = Realm.builder().stepCounting(StepCounting.EXACT).budget(100_000).build();
    String text = "c".repeat(1 << 20);
    realm.function("big", (context, args) -> text);
    assertThat(
            realm.run(
                Engine.compile(
                    """
                const s = big(), out = [];
                const show = m => m === null ? 'null' : m[0] + ':' + m.index;
                out.push(show(/^(a)+b/.exec(s)), show(/^(a)+b/m.exec(s)), show(/^ab/.exec(s)));
                out.push(show(/x(a)+/.exec(s)), show(/^(a)+b/m.exec('x\\nab')));
                out.push(show(/x(a)+/.exec(s + 'xa')), show(/^(a)+b/.exec('ab')));
                const g = /^(a)+b/g;
                g.lastIndex = 1;
                out.push(show(g.exec('ab')), show(/^ab|^cd/.exec('xcd')), show(/ab|^cd/.exec('xcdab')));
                out.push(/a(a)+b|^q/.exec('qaab') && /^q|a(a)+b/.exec('xaab')[0]);
                out.join('|');
                """)))
        .isEqualTo("null|null|null|null|ab:2|xa:1048576|ab:0|null|null|ab:3|aab");
    // A pattern without groups is anchored too. 2000 unanchored searches would also take far more
    // than the default budget, and about a millisecond each. The anchored searches take almost
    // nothing.
    var plain = new Realm();
    plain.function("big", (context, args) -> text);
    long start = System.nanoTime();
    assertThat(
            plain.run(
                Engine.compile(
                    "const s = big(); let hit = false; for (let i = 0; i < 2000; i++) hit ||="
                        + " /^ab/.test(s); hit;")))
        .isEqualTo(false);
    assertThat(System.nanoTime() - start < 1_000_000_000L).isTrue();
  }

  // Literal text that each match contains, at a bounded distance from its start, lets the search
  // skip to the next place where the text is. The skipped positions cost no steps, so the budget
  // is enough for a search of a long input. The results are those of a search at each position.
  @Test
  void requiredTextSearches() {
    var realm = Realm.builder().stepCounting(StepCounting.EXACT).budget(100_000).build();
    String text = "c".repeat(1 << 20);
    realm.function("big", (context, args) -> text);
    assertThat(
            realm.run(
                Engine.compile(
                    """
                const s = big(), out = [];
                const show = m => m === null ? 'null' : m.join('/') + ':' + m.index;
                out.push(show(/(^|[^\\\\])"ab\\((\\d+)\\)/.exec(s)), show(/\\s?;\\s?/.exec(s)));
                out.push(show(/(^|[^\\\\])"ab\\((\\d+)\\)/.exec(s + 'x"ab(12)')));
                out.push(show(/(^|[^\\\\])"ab\\((\\d+)\\)/.exec('"ab(3)')));
                out.push(show(/\\s?;\\s?/.exec(s + ' ; ')), show(/c{2,3}?;/.exec(s + ';')));
                out.join('|');
                """)))
        .isEqualTo("null|null|x\"ab(12)/x/12:1048576|\"ab(3)//3:0| ; :1048576|ccc;:1048573");
    assertThat(
            eval(
                """
                const show = m => m === null ? 'null' : m.join('/') + ':' + m.index;
                const g = /.?ab/g, found = [];
                let m;
                while ((m = g.exec('xabab_ab')) !== null) found.push(show(m));
                const sticky = /.ab/y;
                sticky.lastIndex = 1;
                JSON.stringify([found.join(), show(sticky.exec('xxab')),
                  show(/(a|bc)*d/.exec('abcbcd')), show(/(\\w)\\1xy/.exec('aaxy')),
                  show(/(?<=q)[\\u{1F600}]?z/u.exec('q\\u{1F600}z')), show(/(.)?z/u.exec('\\u{1F600}z')),
                  show(/x(?=y)yz/.exec('xyyz xyz')), show(/.{0}ab/.exec('ab')),
                  'a;b;;c'.split(/\\s?;\\s?/).join(), 'a;b'.replace(/\\s?;/g, '-')])
                """))
        .isEqualTo(
            "[\"xab:0,ab:3,_ab:5\",\"xab:1\",\"abcbcd/bc:0\",\"aaxy/a:0\",\"\ud83d\ude00z:1\","
                + "\"\ud83d\ude00z/\ud83d\ude00:0\",\"xyz:5\",\"ab:0\",\"a,b,,c\",\"a-b\"]");
  }

  // Without the u flag, \A, \z and \Z are the letters A, z and Z, and a match consumes them.
  // \b looks only at word characters, so a combining mark after a letter makes a boundary.
  @Test
  void escapedLettersAndBoundaries() {
    assertThat(
            eval(
                """
                JSON.stringify([/(a)+\\A/.exec('aaA'), /(a)+\\z/.exec('aaz'), /(a)+\\Z$/.exec('aZ'),
                  /a\\b/.exec('a\\u0301'), /(a)+\\b/.exec('a\\u0301'), /\\Ba/.exec('\\u0301a')])
                """))
        .isEqualTo("[[\"aaA\",\"a\"],[\"aaz\",\"a\"],[\"aZ\",\"a\"],[\"a\"],[\"a\",\"a\"],null]");
    // compile() replaces all that the old pattern decided, also where a match can start.
    assertThat(eval("const r = /^a/; r.compile('a'); r.exec('ba').index")).isEqualTo(1d);
  }

  // A match charges steps for each position, term and repetition that it tries, the same in each
  // mode. Thus, the smallest budget that completes a script is the same in each mode.
  @Test
  void regExpSteps() {
    String code =
        """
        const s = 'ab12 cd, '.repeat(40) + 'x';
        [/(\\w+)\\s*(\\d*)/g.exec(s), s.replace(/(?:c|d)+/g, '$&!'), s.split(/,\\s?/).length,
          /((a)|b)+?\\d(?=\\d)/.exec(s), /(?<=b)1/.test(s), /^(?:[a-z\\d]+[ ,]*)*$/.test(s)].join()
        """;
    var budgets = new HashSet<Long>();
    for (ExecutionMode mode : ExecutionMode.values()) {
      long low = 1, high = 10_000_000;
      while (low < high) {
        long mid = (low + high) >>> 1;
        try {
          Realm.builder()
              .stepCounting(StepCounting.EXACT)
              .budget(mid)
              .execution(mode)
              .build()
              .runCommand(code, "steps.js");
          high = mid;
        } catch (JsException e) {
          assertThat(e.kind().jsName()).isEqualTo("Cancelled");
          low = mid + 1;
        }
      }
      budgets.add(low);
    }
    assertThat(budgets).hasSize(1);
  }

  // A repeated group recurses once per repetition in both matchers. On a small thread stack the
  // match moves to a thread with a large one and does not fail, whatever the platform default.
  @Test
  void deepMatches() {
    var outcome = new Object[1];
    Thread small =
        new Thread(
            null,
            () -> {
              var realm =
                  Realm.builder().stepCounting(StepCounting.EXACT).budget(50_000_000).build();
              outcome[0] =
                  realm.run(
                      Engine.compile(
                          "const s = 'ab'.repeat(100000) + 'cd';"
                              + " [/^(?:ab|cd)+$/.test(s), /^(ab|cd)+$/.exec(s)[1],"
                              + " /^(?:ab|cd)+$/.test(s + 'x')].join()"));
            },
            "small-stack",
            256 * 1024);
    small.start();
    try {
      small.join();
    } catch (InterruptedException e) {
      throw new AssertionError(e);
    }
    assertThat(outcome[0]).isEqualTo("true,cd,false");
  }

  @Test
  void systemTimeZones() {
    var saved = TimeZone.getDefault();
    try {
      for (var zone :
          Map.of(
                  "Etc/UTC",
                  "UTC",
                  "Etc/GMT",
                  "UTC",
                  "US/Pacific",
                  "America/Los_Angeles",
                  "Asia/Calcutta",
                  "Asia/Kolkata",
                  "GMT-03:30",
                  "-03:30",
                  "GMT+05:30",
                  "+05:30")
              .entrySet()) {
        TimeZone.setDefault(TimeZone.getTimeZone(zone.getKey()));
        assertThat(eval("new Intl.DateTimeFormat().resolvedOptions().timeZone"))
            .isEqualTo(zone.getValue());
        assertThat(eval("Temporal.Now.timeZoneId()")).isEqualTo(zone.getValue());
        assertThat(eval("Temporal.Now.zonedDateTimeISO().timeZoneId")).isEqualTo(zone.getValue());
      }
      assertThat(
              eval("new Intl.DateTimeFormat('en',{timeZone:'Etc/UTC'}).resolvedOptions().timeZone"))
          .isEqualTo("Etc/UTC");
      assertThat(eval("Temporal.Now.zonedDateTimeISO('US/Pacific').timeZoneId"))
          .isEqualTo("US/Pacific");
    } finally {
      TimeZone.setDefault(saved);
    }
  }

  @Test
  void sharedBodyLinksPerRealm() {
    // One shared body links to distinct typed hosts, boxed hosts and guest functions.
    var script = Engine.compile("(function(x){return price(x)*2;});");
    for (int round = 0; round < 3; round++) {
      var typed =
          Realm.builder()
              .stepCounting(StepCounting.EXACT)
              .budget(10000)
              .execution(ExecutionMode.EAGER)
              .build();
      var boxed =
          Realm.builder()
              .stepCounting(StepCounting.EXACT)
              .budget(10000)
              .execution(ExecutionMode.EAGER)
              .build();
      var guest =
          Realm.builder()
              .stepCounting(StepCounting.EXACT)
              .budget(10000)
              .execution(ExecutionMode.EAGER)
              .build();
      typed.numericFunction("price", n -> n + 2);
      boxed.function("price", (context, args) -> "7");
      guest.run(Engine.compile("function price(x){return x*3;}"));
      var a = typed.run(script);
      var b = boxed.run(script);
      var c = guest.run(script);
      assertThat(typed.call(a, 3)).isEqualTo(10d);
      assertThat(boxed.call(b, 3)).isEqualTo(14d);
      assertThat(guest.call(c, 3)).isEqualTo(18d);
      assertThat(framed(guest)).isEqualTo(0L);
      guest.run(Engine.compile("price=function(x,y){return y===undefined?5:9;};"));
      assertThat(guest.call(c, 3)).isEqualTo(10d);
      assertThat(guest.call(guest.run(script), 3)).isEqualTo(10d);
      assertThat(typed.call(a, 4)).isEqualTo(12d);
      assertThat(boxed.call(b, 4)).isEqualTo(14d);
      fails(
          "ReferenceError",
          () -> {
            var empty =
                Realm.builder()
                    .stepCounting(StepCounting.EXACT)
                    .budget(10000)
                    .execution(ExecutionMode.EAGER)
                    .build();
            empty.call(empty.run(script), 1);
          });
    }
  }

  @Test
  void realmsRunSharedCodeConcurrently() throws Exception {
    var source =
        Engine.compile(
            "function price(x){return x*3;} function bill(x){return price(x)*2;} bill(4);");
    try (var workers = java.util.concurrent.Executors.newFixedThreadPool(4)) {
      var results = new ArrayList<java.util.concurrent.Future<Object>>();
      for (int i = 0; i < 24; i++) results.add(workers.submit(() -> new Realm().run(source)));
      for (var result : results) assertThat(result.get()).isEqualTo(24d);
    }
  }

  @Test
  void manyEagerFunctionsNeedNoFrame() {
    var realm =
        Realm.builder()
            .stepCounting(StepCounting.EXACT)
            .budget(10000)
            .execution(ExecutionMode.EAGER)
            .build();
    for (int i = 0; i < 300; i++) {
      var fn = realm.run(Engine.compile("(function(x){return x+" + i + ";});"));
      assertThat(realm.call(fn, 7)).isEqualTo(i + 7d);
    }
    assertThat(framed(realm)).isEqualTo(0L);
  }

  // A class already present in this JVM does not exercise the persistent cache.
  static void freshFile(Path file, Path cache, String expected, String state) throws Exception {
    var process =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Drocksteady.cacheDir=" + cache,
                "-cp",
                System.getProperty("java.class.path"),
                Checks.class.getName(),
                "fileCache",
                file.toString(),
                expected,
                state)
            .inheritIO()
            .start();
    assertThat(process.waitFor()).isEqualTo(0);
  }

  @Test
  void diskCacheReusesAndRejectsEntries() throws Exception {
    Path dir = Files.createTempDirectory("rocksteady-check");
    String previous = System.getProperty("rocksteady.cacheDir");
    Path cache = dir.resolve("cache"), file = dir.resolve("input.ts");
    try {
      System.setProperty("rocksteady.cacheDir", cache.toString());
      // A loop around a call: the cached form must restore every resume point.
      Files.writeString(
          file,
          "function step(i:number){return i+1;}"
              + " function price(x:number){let t=0;for(let i=0;i<x;i++)t=t+step(i);return t+2;}"
              + " price(4);");
      freshFile(file, cache, "12", "miss");
      freshFile(file, cache, "12", "hit");
      Files.writeString(
          file,
          "function step(i:number){return i+1;}"
              + " function price(x:number){let t=0;for(let i=0;i<x;i++)t=t+step(i);return t*2;}"
              + " price(4);");
      freshFile(file, cache, "20", "miss");
      if (Files.isDirectory(cache)) {
        try (var entries = Files.list(cache)) {
          for (Path entry : entries.toList()) Files.write(entry, new byte[50]);
        }
        freshFile(file, cache, "20", "miss");
      }
      System.setProperty("rocksteady.cacheDir", "");
      assertThat(new Realm().runtime.scripts.run(file)).isEqualTo(20d);
    } finally {
      restoreCacheDir(previous);
      try (var paths = Files.walk(dir)) {
        for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
      }
    }
  }

  static void restoreCacheDir(String previous) {
    if (previous == null) System.clearProperty("rocksteady.cacheDir");
    else System.setProperty("rocksteady.cacheDir", previous);
  }

  @Test
  void typeScriptStripsTypes() throws Exception {
    String previous = System.getProperty("rocksteady.cacheDir");
    // Disable the disk cache, so that these scripts do not write to the cache of the user.
    System.setProperty("rocksteady.cacheDir", "");
    try {
      typeStripping();
    } finally {
      restoreCacheDir(previous);
    }
  }

  static void typeStripping() throws Exception {
    var r = new Realm();
    List<Object> printed = new ArrayList<>();
    r.function(
        "print",
        (context, args) -> {
          printed.add(args.get(0));
          return Engine.UNDEFINED;
        });
    r.runtime.scripts.run(Path.of("examples/pricing.ts"));
    assertThat(printed).isEqualTo(List.of(108d));
    assertThat(
            r.run(
                Engine.compileTypeScript(
                    """
                type Pair<T> = { value: T; extra?: string };
                interface Box extends Pair<number> { nested?: Array<Array<number>> }
                function id<T>(v: T): T { return v; }
                const f = (n: number, extra?: string): number => n+1;
                const box = {value: 41} satisfies Box;
                f(id<number>(box!.value as number));
                """)))
        .isEqualTo(42d);
    assertThat(r.run(Engine.compileTypeScript("const mismatch: number='as: number'; mismatch;")))
        .isEqualTo("as: number");
    assertThat(r.run(Engine.compileTypeScript("const as = 1; as;"))).isEqualTo(1d);
    assertThat(r.run(Engine.compileTypeScript("1 < 2 && 5 > 3;"))).isEqualTo(true);
    for (String invalid :
        List.of(
            "enum Color {Red}",
            "class Foo {constructor(public x:number){}}",
            "namespace N {let x=1;}",
            "let x: = 1;")) fails("SyntaxError", () -> Engine.compileTypeScript(invalid));
    fails("SyntaxError", () -> Engine.compile("const n: number=3;"));
    var dir = Files.createTempDirectory("rocksteady-module");
    Path dep = dir.resolve("dep.ts"), main = dir.resolve("main.ts");
    try {
      Files.writeString(
          dep, "export type N=number;export function inc(x:number):number{return x+1;}");
      Files.writeString(
          main,
          "import type {Missing} from './absent.ts'; import {type N, inc} from"
              + " './dep.ts';print(inc(41));");
      r.runtime.scripts.run(main);
      assertThat(printed).isEqualTo(List.of(108d, 42d));
      Files.writeString(main, "import('./dep.ts').then(ns=>print(ns.inc(9)));");
      r.runtime.scripts.run(main);
      r.drainJobs();
      assertThat(printed).isEqualTo(List.of(108d, 42d, 10d));
      Files.writeString(main, "export const result=await Promise.resolve(11);print(result);");
      r.runtime.scripts.run(main);
      assertThat(printed).isEqualTo(List.of(108d, 42d, 10d, 11d));
    } finally {
      Files.deleteIfExists(dep);
      Files.deleteIfExists(main);
      Files.delete(dir);
    }
  }

  @Test
  void typedCalls() throws Exception {
    var source = Engine.compile(Files.readString(Path.of("examples/order.js")));
    var fast =
        Realm.builder()
            .stepCounting(StepCounting.EXACT)
            .budget(1000)
            .execution(ExecutionMode.EAGER)
            .build();
    Object add = fast.run(Engine.compile("(function(a,b){return a+b;});"));
    assertThat(fast.call(add, 1, 2)).isEqualTo(3d);
    assertThat(fast.call(add, 1d, 3)).isEqualTo(4d);
    assertThat(fast.call(add, "x", 2)).isEqualTo("x2");
    assertThat(fast.call(add, new Object[] {1, 2})).isEqualTo(3d);
    assertThat(fast.call(add, 1)).isEqualTo(Double.NaN);
    // The string and the missing argument needed frames.
    assertThat(framed(fast)).isEqualTo(2L);
    fails("TypeError", () -> new Realm().call(add, 1, 2));
    var dynamic =
        Realm.builder()
            .stepCounting(StepCounting.EXACT)
            .budget(1000)
            .execution(ExecutionMode.EAGER)
            .build();
    Object[] replies = {"25", 40d, java.math.BigInteger.ONE, null};
    int[] index = {0};
    dynamic.function("price", (context, a) -> replies[index[0]++]);
    var priced = dynamic.run(source);
    assertThat(dynamic.call(priced, 0, 4)).isEqualTo(90d);
    assertThat(dynamic.call(priced, 1, 3)).isEqualTo(108d);
    fails("TypeError", () -> dynamic.call(priced, 1, 3));
    assertThat(dynamic.call(priced, 1, 3)).isEqualTo(0d);
    // Only the first reply, a string, failed a type guard and finished in a frame.
    assertThat(framed(dynamic)).isEqualTo(1L);
    var realm = new Realm();
    int[] calls = {0};
    realm.numericFunction(
        "price",
        x -> {
          calls[0]++;
          return price(x);
        });
    var fn = realm.run(source);
    var order = realm.bindBinary(fn);
    assertThat(order.applyAsDouble(1, 3)).isEqualTo(108d);
    assertThat(realm.call(fn, 0, 4)).isEqualTo(90d);
    assertThat(framed(realm)).isEqualTo(0L);
    assertThat(realm.call(fn, "0", 1)).isEqualTo(25d);
    fails("Error", () -> order.applyAsDouble(2, 3));
    assertThat(calls[0]).isEqualTo(4);
    var other = new Realm();
    fails("TypeError", () -> other.bindBinary(fn));
    other.numericFunction("price", x -> 1d);
    assertThat(other.bindBinary(other.run(source)).applyAsDouble(1, 3)).isEqualTo(3d);
    var captured = realm.run(Engine.compile("(function(k){return function(n){return k+n;};})(3);"));
    assertThat(realm.bindUnary(captured).applyAsDouble(2)).isEqualTo(5d);
    var strict = Realm.builder().stepCounting(StepCounting.EXACT).budget(4).build();
    int[] effects = {0};
    strict.numericFunction(
        "hit",
        x -> {
          effects[0]++;
          return x;
        });
    var call = strict.bindUnary(strict.run(Engine.compile("(function(x){return hit(x)+1;});")));
    fails("Cancelled", () -> call.applyAsDouble(1));
    assertThat(effects[0]).isEqualTo(1);
    fails("Cancelled", () -> call.applyAsDouble(1));
    var recursive = Realm.builder().stepCounting(StepCounting.EXACT).budget(80).build();
    var ref = new java.util.function.DoubleUnaryOperator[1];
    recursive.numericFunction("again", x -> ref[0].applyAsDouble(x));
    ref[0] = recursive.bindUnary(recursive.run(Engine.compile("(function(x){return again(x);});")));
    fails("Cancelled", () -> ref[0].applyAsDouble(1));
  }

  static double price(double id) {
    if (id == 0) return 25;
    if (id == 1) return 40;
    throw new IllegalArgumentException();
  }

  static void conformance() throws Exception {
    int count = 0;
    for (String type : List.of("let", "const")) {
      var dir = Path.of("test262/test/language/statements", type);
      try (var files = Files.newDirectoryStream(dir, "block-local-*before-initialization*.js")) {
        for (Path file : files) {
          var r = new Realm();
          Suite.setup(r);
          r.run(Engine.compile(Files.readString(file)));
          count++;
        }
      }
    }
    assertThat(count).isEqualTo(7);
    Map<String, Object> harnessNegative =
        Map.of("negative", Map.of("phase", "runtime", "type", "Test262Error"));
    assertThat(Suite.run("throw new Test262Error();", harnessNegative, List.of()))
        .isEqualTo("harness-pass");
    assertThat(Suite.run("throw {name:'Test262Error'};", harnessNegative, List.of()))
        .isEqualTo("fail");
    var diagnostic = new Realm();
    assertThat(
            diagnostic.run(
                Engine.compile(
                    """
                Function("return this")() === globalThis &&
                new Function("return this")() === globalThis &&
                Function("return this").call(null) === globalThis &&
                Function("return this").call(2).valueOf() === 2 &&
                Function("'use strict';return this")() === undefined;
                """)))
        .isEqualTo(true);
    assertThat(diagnostic.run(Engine.compile("Function('a','a','return a')(1,2);"))).isEqualTo(2d);
    assertThat(diagnostic.run(Engine.compile("Function('return this===this').call(2);")))
        .isEqualTo(true);
    fails(
        "SyntaxError",
        () -> diagnostic.run(Engine.compile("Function('a','a','\"use strict\";return a');")));
    assertThat(diagnostic.run(Engine.compile("Function('o','with(o){x++;return x;}')({x:2});")))
        .isEqualTo(3d);
    fails(
        "SyntaxError",
        () -> diagnostic.run(Engine.compile("Function(\"'use strict';with({}){}\");")));
    fails(
        "SyntaxError",
        () -> diagnostic.run(Engine.compile("Function(\"function eval(){'use strict';}\");")));
    var forced = Realm.builder().forceStrict().build();
    fails("SyntaxError", () -> forced.run(Engine.compile("Function('with({}){}');")));
    fails("RangeError", () -> diagnostic.run(Engine.compile("new ArrayBuffer(256*1024*1024+1);")));
    assertThat(diagnostic.run(Engine.compile("new ArrayBuffer(128*1024*1024).byteLength;")))
        .isEqualTo(134217728d);
    fails("SyntaxError", () -> forced.run(Engine.compile("Function('a','a','return a');")));
    assertThat(forced.run(Engine.compile("Function('return this')() === undefined;")))
        .isEqualTo(true);
    assertThat(
            Suite.run(
                """
            $262.agent.start(`
               $262.agent.receiveBroadcast((buf,id)=>{
                 buf.grow(8);
                 Atomics.add(new Int32Array(buf),0,1);
                 $262.agent.report(id);
                 $262.agent.leaving();
               });
            `);
            let b=new SharedArrayBuffer(4,{maxByteLength:8});
            $262.agent.broadcast(b,17);
            let message;
            while((message=$262.agent.getReport())===null)$262.agent.sleep(1);
            assert.sameValue(message,'17');
            assert.sameValue(b.byteLength,8);
            assert.sameValue(Atomics.load(new Int32Array(b),0),1);
            """,
                Map.of(),
                List.of()))
        .isEqualTo("harness-pass");
    var includes = Map.<String, Object>of("includes", List.of("fnGlobalObject.js"));
    assertThat(
            Suite.run(
                "assert.sameValue(fnGlobalObject(),globalThis);"
                    + "assert.sameValue(Function('\"use strict\";return this;')(),undefined);",
                includes,
                List.of()))
        .isEqualTo("harness-pass");
    assertThat(
            Suite.run(
                "let r=$262.createRealm();assert.notSameValue(r.global.TypeError,TypeError);assert.sameValue(r.evalScript('1+2'),3);let"
                    + " other=r.global.Function('throw new"
                    + " TypeError()');assert.throws(r.global.TypeError,other);",
                Map.of(),
                List.of()))
        .isEqualTo("harness-pass");
    assertThat(
            Suite.run(
                "let child=$262.createRealm();child.evalScript('for(;;){}');", Map.of(), List.of()))
        .isEqualTo("limit");
    var parseNegative =
        Map.<String, Object>of("negative", Map.of("phase", "parse", "type", "SyntaxError"));
    var resolutionNegative =
        Map.<String, Object>of("negative", Map.of("phase", "resolution", "type", "SyntaxError"));
    assertThat(
            Suite.run("import {missing} from './entry.js';", resolutionNegative, List.of("module")))
        .isEqualTo("harness-pass");
    assertThat(Suite.run("throw new SyntaxError();", resolutionNegative, List.of("module")))
        .isEqualTo("runtime-error");
    var runtimeNegative =
        Map.<String, Object>of("negative", Map.of("phase", "runtime", "type", "ReferenceError"));
    assertThat(Suite.run("function f(...x,y){}", parseNegative, List.of()))
        .isEqualTo("harness-pass");
    assertThat(Suite.run("function f(", parseNegative, List.of())).isEqualTo("unverified-negative");
    assertThat(Suite.run("throw new SyntaxError();", parseNegative, List.of())).isEqualTo("fail");
    assertThat(Suite.run("function f(...x,y){}", runtimeNegative, List.of()))
        .isEqualTo("compile-error");
    assertThat(Suite.run("x;let x;", runtimeNegative, List.of())).isEqualTo("harness-pass");
    assertThat(Suite.run("unavailableHost;", runtimeNegative, List.of()))
        .isEqualTo("unverified-negative");
    String reviewed =
        Files.readString(Suite.root.resolve("language/statements/switch/scope-lex-class.js"));
    assertThat(Suite.run(reviewed, runtimeNegative, List.of())).isEqualTo("harness-pass");
    assertThat(Suite.run(reviewed + "\n", runtimeNegative, List.of()))
        .isEqualTo("unverified-negative");
    assertThat(
            Suite.run(
                "let x=Promise.withResolvers();Promise.all([x.promise,{then(ok,fail){ok(4);fail(0);}}]).finally(()=>{}).then(a=>assert.compareArray(a,[3,4])).then($DONE,$DONE);x.resolve(3);",
                Map.of(),
                List.of("async")))
        .isEqualTo("harness-pass");
    assertThat(
            Suite.run(
                "Promise.any([Promise.reject(2)]).catch(e=>assert.sameValue(e.errors[0],2)).then($DONE,$DONE);",
                Map.of(),
                List.of("async")))
        .isEqualTo("harness-pass");
    assertThat(
            Suite.run(
                "class C{static async *f([x=4]=[]){yield x;}}"
                    + " C.f().next().then(v=>assert.sameValue(v.value,4)).then($DONE,$DONE);",
                Map.of(),
                List.of("async")))
        .isEqualTo("harness-pass");
    assertThat(
            Suite.run(
                "async function f(){let n=0;for await(let [x] of (async function*(){yield*"
                    + " [[42]];})()){n+=x;}assert.sameValue(n,42);} f().then($DONE,$DONE);",
                Map.of(),
                List.of("async")))
        .isEqualTo("harness-pass");
    assertThat(
            Suite.run(
                "async function* gen(){for await(let v of [Promise.resolve(3)])yield await v;return"
                    + " 5;}let"
                    + " g=gen(),log=[];g.next().then(v=>log.push(v.value));g.next().then(v=>{assert.sameValue(v.done,true);assert.sameValue(v.value,5);assert.sameValue(log[0],3);}).then($DONE,$DONE);",
                Map.of(),
                List.of("async")))
        .isEqualTo("harness-pass");
    assertThat(
            Suite.run(
                "verifyProperty({x:1},'x',{value:1,writable:true,enumerable:true,configurable:true});",
                Map.of("includes", List.of("propertyHelper.js")),
                List.of()))
        .isEqualTo("harness-pass");
    assertThat(Suite.run("Promise.resolve().then($DONE);", Map.of(), List.of("async")))
        .isEqualTo("harness-pass");
    assertThat(Suite.run("Promise.resolve();", Map.of(), List.of("async")))
        .isEqualTo("async-incomplete");
    assertThat(Suite.run("$DONE();$DONE();", Map.of(), List.of("async"))).isEqualTo("fail");
    assertThat(Suite.run("$DONE(new Error('failure'));", Map.of(), List.of("async")))
        .isEqualTo("fail");
    assertThat(Suite.run("assert.compareArray([1,NaN],[1,NaN]);", Map.of(), List.of()))
        .isEqualTo("harness-pass");
    assertThat(Suite.run("assert.sameValue(1,2);", Map.of(), List.of())).isEqualTo("fail");
    assertThat(Suite.run("assert.throws(TypeError,function(){missing;});", Map.of(), List.of()))
        .isEqualTo("fail");
    assertThat(Suite.run("assert.throws(TypeError,function(){});", Map.of(), List.of()))
        .isEqualTo("fail");
    System.out.println(count + " Test262 TDZ cases passed");
  }

  static void measure(String name, String workload, double expected, IntToDoubleFunction call) {
    measure(name, workload, expected, call, 50000);
  }

  static void measure(
      String name, String workload, double expected, IntToDoubleFunction call, int count) {
    var bean =
        (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
    for (int round = -5; round < 5; round++) {
      long before = bean.getCurrentThreadAllocatedBytes();
      long start = System.nanoTime();
      double sum = 0;
      for (int i = 0; i < count; i++) sum += call.applyAsDouble(i % 2);
      long elapsed = System.nanoTime() - start;
      long allocated = bean.getCurrentThreadAllocatedBytes() - before;
      assertThat(sum).isEqualTo((count / 2d) * expected);
      if (round < 0) continue;
      System.out.println(name + " round " + round + " bytes/" + workload + " " + allocated / count);
      System.out.println(name + " round " + round + " ns/" + workload + " " + elapsed / count);
    }
  }

  static void benchmark() throws Exception {
    String source = Files.readString(Path.of("examples/order.js"));
    var realm = new Realm();
    realm.function("price", (context, a) -> price((double) a.get(0)));
    var fn = realm.run(Engine.compile(source));
    measure("Rocksteady", "order", 183, i -> (double) realm.call(fn, i, 3));
    var baseline =
        Realm.builder()
            .stepCounting(StepCounting.EXACT)
            .budget(1_000_000)
            .execution(ExecutionMode.BASELINE)
            .build();
    baseline.function("price", (context, a) -> price((double) a.get(0)));
    var cold = baseline.run(Engine.compile(source));
    measure("Baseline", "order", 183, i -> (double) baseline.call(cold, i, 3));
    var typed = new Realm();
    typed.numericFunction("price", Checks::price);
    long start = System.nanoTime();
    var pricing = typed.bindBinary(typed.run(Engine.compile(source)));
    System.out.println("bind ns/order " + (System.nanoTime() - start));
    measure("Typed", "order", 183, i -> pricing.applyAsDouble(i, 3));
    assertThat(framed(typed)).isEqualTo(0L);
    measure(
        "Java",
        "order",
        183,
        i -> {
          double total = price(i) * 3;
          return total >= 100 ? total * 0.9 : total;
        });
    try (Context cx = Context.enter()) {
      cx.setLanguageVersion(Context.VERSION_ES6);
      var scope = cx.initStandardObjects();
      scope.put(
          "price",
          scope,
          new BaseFunction() {
            @Override
            public Object call(Context c, Scriptable s, Scriptable self, Object[] args) {
              return price(Context.toNumber(args[0]));
            }
          });
      var order = (Function) cx.compileString(source, "order.js", 1, null).exec(cx, scope);
      measure(
          "Rhino",
          "order",
          183,
          i -> Context.toNumber(order.call(cx, scope, scope, new Object[] {i, 3})));
      record Workload(String name, String source, int pair) {}
      for (var workload :
          List.of(
              new Workload(
                  "loop", "(function(n){let i=0;while(i<10){n=n+i;i=i+1;}return n;});", 91),
              new Workload("object", "(function(n){const o={x:n};o.x=o.x+2;return o.x;});", 5))) {
        var jsFn = realm.run(Engine.compile(workload.source));
        var rhinoFn =
            (Function) cx.compileString(workload.source, workload.name, 1, null).exec(cx, scope);
        measure("Rocksteady", workload.name, workload.pair, i -> (double) realm.call(jsFn, i));
        measure(
            "Rhino",
            workload.name,
            workload.pair,
            i -> Context.toNumber(rhinoFn.call(cx, scope, scope, new Object[] {i})));
        var slow = baseline.run(Engine.compile(workload.source));
        measure("Baseline", workload.name, workload.pair, i -> (double) baseline.call(slow, i));
        long before = framed(typed);
        start = System.nanoTime();
        var fast = typed.bindUnary(typed.run(Engine.compile(workload.source)));
        System.out.println("bind ns/" + workload.name + " " + (System.nanoTime() - start));
        measure("Typed", workload.name, workload.pair, fast::applyAsDouble);
        assertThat(framed(typed)).isEqualTo(before);
        measure(
            "Java",
            workload.name,
            workload.pair,
            workload.name.equals("loop")
                ? i -> {
                  double n = i;
                  for (int j = 0; j < 10; j++) n += j;
                  return n;
                }
                : i -> {
                  class Item {
                    double x;
                  }
                  var o = new Item();
                  o.x = i;
                  o.x += 2;
                  return o.x;
                });
      }
    }
    accessBenchmark();
    moduleBenchmark(source);
  }

  static void moduleBenchmark(String orderScript) {
    String source = "export " + orderScript;
    var realm = new Realm();
    realm.function("price", (context, args) -> price((double) args.get(0)));
    String id = "order.mjs";
    ModuleResolver resolver = name -> id.equals(name) ? source : null;
    measure(
        "Compile",
        "moduleLoad",
        183,
        i -> {
          var exports = realm.runModule(id, Engine.compileModule(source), resolver);
          return (double) realm.call(exports.get("order"), i, 3);
        },
        2000);
    measure(
        "Fresh",
        "moduleLoad",
        183,
        i -> {
          var exports = realm.runModule(id, resolver);
          return (double) realm.call(exports.get("order"), i, 3);
        },
        2000);
    assertThat(realm.diagnostics().get("moduleCodeHits")).isEqualTo(19999L);
    Object order = realm.runModule(id, resolver).get("order");
    measure("Rocksteady", "moduleCall", 183, i -> (double) realm.call(order, i, 3));
    var shared = Realm.builder().modules(resolver).reuseModules().build();
    shared.function("price", (context, args) -> price((double) args.get(0)));
    measure(
        "Instance",
        "moduleLoad",
        183,
        i -> (double) shared.call(shared.runModule(id).get("order"), i, 3));
    assertThat(shared.diagnostics().get("moduleCodeHits")).isEqualTo(0L);
    String cjs = orderScript + "\nmodule.exports=order;";
    var common = Realm.builder().modules(name -> cjs).commonJS().build();
    common.function("price", (context, args) -> price((double) args.get(0)));
    measure(
        "CommonJS",
        "moduleLoad",
        183,
        i -> (double) common.call(common.requireMain("order.cjs").exports(), i, 3));
    Object required = common.requireMain("order.cjs").exports();
    measure("CommonJS", "moduleCall", 183, i -> (double) common.call(required, i, 3));
  }

  static void accessBenchmark() {
    var realm = new Realm();
    Object read = realm.run(Engine.compile("(function(a,i){return a[i];});"));
    Object array = realm.run(Engine.compile("[2,3];"));
    Object typed = realm.run(Engine.compile("new Uint8Array([2,3]);"));
    Object literal = realm.run(Engine.compile("({a:2,b:3});"));
    measure("Rocksteady", "arrayRead", 5, i -> (double) realm.call(read, array, i));
    measure(
        "Rocksteady", "stringRead", 5, i -> ((String) realm.call(read, "23", i)).charAt(0) - '0');
    measure("Rocksteady", "typedRead", 5, i -> (double) realm.call(read, typed, i));
    measure(
        "Rocksteady", "keyRead", 5, i -> (double) realm.call(read, literal, i == 0 ? "a" : "b"));
    Object control = realm.run(Engine.compile("(function(a,i){return i;});"));
    Object loop =
        realm.run(
            Engine.compile("(function(a,i){let n=0;for(let j=0;j<64;j++)n+=a[j%2];return n;});"));
    measure("Rocksteady", "callOnly", 1, i -> (double) realm.call(control, array, i));
    measure("Rocksteady", "loopRead", 320, i -> (double) realm.call(loop, array, i), 3000);
  }
}
