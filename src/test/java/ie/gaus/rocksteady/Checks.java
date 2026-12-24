package ie.gaus.rocksteady;

import ie.gaus.rocksteady.internal.bytecode.BytecodeLinkageChecks;
import ie.gaus.rocksteady.internal.compiler.LexerChecks;
import java.nio.file.*;
import java.util.*;
import java.util.function.IntToDoubleFunction;
import org.mozilla.javascript.*;

public class Checks {
  // Calls that ran in a frame so far. A call served without one, by whichever tier, adds nothing.
  static long framed(Realm realm) {
    return realm.diagnostics().get("framedCalls");
  }

  static void eq(Object expected, Object actual) {
    if (!Objects.equals(expected, actual))
      throw new AssertionError("Expected " + expected + " got " + actual);
  }

  static void fails(String kind, Runnable action) {
    try {
      action.run();
    } catch (JsException e) {
      eq(kind, e.kind().jsName());
      return;
    }
    throw new AssertionError("Missing " + kind);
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
        eq(Double.valueOf(args[2]), realm.runtime.scripts.run(Path.of(args[1])));
        if (Files.isDirectory(Path.of(System.getProperty("rocksteady.cacheDir")))) {
          eq(
              true,
              args[3].equals("hit")
                  ? realm.runtime.scripts.diskCacheHits() > 0
                      && realm.runtime.scripts.diskCacheMisses() == 0
                  : realm.runtime.scripts.diskCacheMisses() > 0);
        }
      }
      default -> verify();
    }
  }

  static void verify() throws Exception {
    BytecodeLinkageChecks.run();
    LexerChecks.run();
    sharedCodeChecks();
    CallChecks.run();
    LocalChecks.run();
    LiteralChecks.run();
    ModuleCodeChecks.run();
    ModuleAccessChecks.run();
    ModulePathChecks.run();
    ModuleInstanceChecks.run();
    eq(
        "3:7",
        eval(
            """
        let n = 0, seen = 0;
        if (n++, true) seen += n;
        while (n++, n < 3) seen += n;
        do { seen++; } while (seen++, seen < 6);
        try { throw n++, seen; } catch (value) { (n - 1) + ":" + value; }
        """));
    fails("SyntaxError", () -> eval("if (0,) {}"));
    fails("SyntaxError", () -> eval("for (const x of 0, []) {}"));
    CommonJSChecks.run();
    NativeChecks.run();
    JobChecks.run();
    GuestStackChecks.run();
    SourceMapChecks.run();
    AbortChecks.run();
    LibraryChecks.run();
    var inferred = new Realm();
    eq(
        26d,
        inferred.run(
            Engine.compile(
                """
                function square(x){return x*x;}
                function score(a,b){let n=a+b;return square(n)+1;}
                const count=1+1;
                score(count,3);
                """)));
    eq(6d, inferred.run(Engine.compile("square=function(n){return n;}; score(2,3);")));
    eq("231", inferred.run(Engine.compile("score('2',3);")));
    var automatic = new Realm();
    eq(
        13d,
        automatic.run(
            Engine.compileTypeScript(
                """
                function mul(a:number,b:number):number{return a*b;}
                function cost(n:number):number{return mul(n,3)+1;}
                cost(4);
                """)));
    eq(7d, eval("function f([{v=5}={},...tail]=[{},1,2]){return v+tail.length;}f();"));
    eq(8d, eval("const {a,...rest}={a:1,b:8};rest.b;"));
    eq(7d, eval("const f=({x},...tail)=>x+tail[0];f({x:3},4);"));
    eq(2d, eval("let x=1,y=2;[x,y]=[y,x];x;"));
    eq(
        1d,
        eval(
            "let closed=0;function* g(){try{yield 1;yield 2;}finally{closed++;}}const"
                + " [x]=g();closed;"));
    eq(1d, eval("let n=0;function* f([x=++n]=[]){yield x;}const it=f();n;"));
    fails("TypeError", () -> eval("function f({x}){}f(null);"));
    fails("SyntaxError", () -> Engine.compile("let [x,...y,z]=[];"));
    eq(10d, eval("let total=0;for(const [x,y] of [[1,2],[3,4]]){total+=x+y;}total;"));
    eq(3d, eval("let a=[];for(let n of [1,2])a.push(()=>n);a[0]()+a[1]();"));
    eq(6d, eval("function sum(a,b,c){return a+b+c;}sum(...[1,...[2],3]);"));
    eq(3d, eval("const a={x:1};const b={...a,y:2};b.x+b.y;"));
    fails("SyntaxError", () -> Engine.compile("...a;"));
    eq(
        5d,
        eval("class A{#x=2;#add(y){return this.#x+y;} get(){return this.#add(3);}}new A().get();"));
    eq(3d, eval("class A{static a=1;static{this.a+=2;} x=A.a;[1]=this.x;}new A()[1];"));
    eq(1d, eval("class A{static #m([x=1]=[]){return x;}static get m(){return this.#m;}} A.m();"));
    eq(
        7d,
        eval(
            "class A { #a; set #x(v){this.#a=v;} get #x(){return this.#a;} run(){this.#x=7;return"
                + " this.#x;}}new A().run();"));
    fails("TypeError", () -> eval("class A{#n=4;f(o){return o.#n;}} new A().f({});"));
    fails("SyntaxError", () -> Engine.compile("class A{f(){return this.#absent;}}"));
    fails("SyntaxError", () -> Engine.compile("class A{#n;#n;}"));
    eq("inner", eval("const outer=function inner(){return inner.name;};outer();"));
    eq("f", eval("const [f=(()=>{})]=[];f.name;"));
    eq("", eval("const [f=(0,function(){})]=[];f.name;"));
    eq(1d, eval("function f(x,y=1,...z){}f.length;"));
    eq(
        "1::name,extra,length:3:kept",
        eval(
            """
        const [a,b] = [1,2].map(n => (x, y=0) => n+x+y);
        Object.defineProperty(a, "name", {value:"kept"});
        delete a.length;
        a.extra = true;
        Object.defineProperty(a, "length", {value:3});
        [b.length,b.name,Reflect.ownKeys(a).join(","),a.length,a.name].join(":");
        """));
    eq(
        "abs:1:renamed:1",
        eval(
            """
        const abs = Math.abs;
        const old = abs.name + ':' + abs.length;
        Object.defineProperty(abs, "name", {value:"renamed"});
        old + ':' + abs.name + ':' + abs.length;
        """));
    eq(42d, eval("({get ['x'](){return 42;}}).x;"));
    eq(3d, eval("let o={};Object.defineProperties(o,{x:{value:3}});o.x;"));
    eq(
        true,
        eval(
            "let o={};try{Object.defineProperties(o,{a:{value:1},b:{get:2}});}catch(e){} !('a' in"
                + " o);"));
    eq(7d, eval("const o=Object.create(null,{x:{get(){return 7;}}});Object.freeze(o);o.x;"));
    eq(true, eval("let o=Object.seal({x:1});Object.isSealed(o)&&!Object.isFrozen(o);"));
    eq(42d, eval("new Number(41).valueOf()+1;"));
    eq("b", eval("new String('abc')[1];"));
    eq(true, eval("new Boolean(false) instanceof Boolean;"));
    eq(3d, eval("Object.fromEntries([['x',3]]).x;"));
    eq(
        "42",
        eval("Array.prototype.reduceRight.call({0:2,get 1(){return 4;},length:2},(a,b)=>a+b,'');"));
    eq(
        "string:255,number:255,string:256,number:256",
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
            """));
    eq(6d, eval("Array.prototype.at.call({4294967296:6,length:4294967297},-1)"));
    eq(2d, eval("[1,,1].lastIndexOf(1);"));
    eq(-1d, eval("[1,,1].lastIndexOf(1,-4);"));
    eq(
        false,
        eval(
            "let b=new ArrayBuffer(4,{maxByteLength:8});Reflect.preventExtensions(new"
                + " Uint8Array(b,0,1));"));
    fails("TypeError", () -> eval("Object.seal(new Uint8Array(1));"));
    eq(
        1d,
        eval("let a=new Uint8Array(1);Object.defineProperty(a,'length',{value:0});[...a].length;"));
    eq("0,index,input,groups", eval("Object.keys(/a/.exec('a')).join();"));
    eq(
        1d,
        eval("Object.defineProperty(Array.prototype,0,{set(){throw 1;}});[].toSpliced(0,0,1)[0];"));
    eq("2,4,6", eval("Array.from([1,2,3],x=>x*2).join();"));
    eq("1,4,5,3", eval("let a=[1,2,3];a.splice(1,1,4,5);a.join();"));
    eq("2,3,3", eval("[1,2,3].copyWithin(0,1).join();"));
    eq("1,2,3", eval("[[1],[2,3]].flat().join();"));
    eq(true, eval("let a=[,2];let b=a.toReversed();(1 in b)&&!(0 in a);"));
    eq("1,3", eval("[3,1].toSorted((a,b)=>a-b).join();"));
    eq(4d, eval("const it=[4].values();it.next().value;"));
    fails("TypeError", () -> eval("delete Array.prototype[Symbol.iterator];const [n]=[1];"));
    eq(
        4660d,
        eval(
            "let b=new ArrayBuffer(4);let d=new"
                + " DataView(b);d.setUint16(1,4660,true);d.getUint16(1,true);"));
    eq(
        "2,2,2:1",
        eval("let n=0;let a=new Uint8Array(3);a.fill({valueOf(){n++;return 2}});a.join()+':'+n;"));
    eq(
        true,
        eval(
            "let a=new Uint8Array([1,2]);let b=new"
                + " Uint8Array(a.buffer.sliceToImmutable(1));a[1]=3;b[0]===2&&!Reflect.set(b,'0',4)&&!Object.getOwnPropertyDescriptor(b,'0').writable;"));
    eq(true, eval("class T extends Uint16Array{} T.from([2,3]) instanceof T;"));
    eq("5e-324", eval("String(Number.MIN_VALUE);"));
    eq(
        false,
        eval(
            "let x=[1,2];Reflect.set(x,'length',{valueOf(){Object.defineProperty(x,'length',{writable:false});return"
                + " 0}});"));
    fails("RangeError", () -> eval("Array.prototype.slice.call({length:2**32},0,2**32);"));
    eq(
        "1,2",
        eval("class A extends Array {} let a=A.from([1,2]);a instanceof A&&a.slice().join();"));
    eq("[object Boolean]", eval("Array.prototype.toString.call(false);"));
    eq(255d, eval("new Uint8Array([257,-1])[1];"));
    eq("2,11,30", eval("new Int16Array([11,30,2]).sort().join(',');"));
    eq("1,1,2", eval("let t=new Uint8Array([1,2,3]);t.set(t.subarray(0,2),1);t.join(',');"));
    eq(
        4d,
        eval(
            "let b=new ArrayBuffer(2,{maxByteLength:8});let t=new"
                + " Uint16Array(b);b.resize(8);t.length;"));
    eq(new java.math.BigInteger("18446744073709551615"), eval("new BigUint64Array([-1n])[0];"));
    fails("RangeError", () -> eval("new DataView(new ArrayBuffer(1)).getInt32(0);"));
    fails(
        "TypeError",
        () -> eval("let b=new ArrayBuffer(2);let v=new DataView(b);b.transfer();v.getUint8(0);"));
    eq(true, eval("Object.hasOwn(new Uint8Array(1),'0');"));
    fails(
        "TypeError",
        () ->
            eval(
                "let b=new ArrayBuffer(2,{maxByteLength:4});let t=new"
                    + " Uint8Array(b);Object.defineProperty(t,'length',{value:4});Array.prototype.sort.call(t,function(){b.resize(4);return"
                    + " 0;});"));
    eq(
        "1,3,4",
        eval(
            "let s=new Set([1,2,3]);let"
                + " a=[];s.forEach(x=>{a.push(x);if(x===1){s.delete(1);s.delete(2);s.add(4);}});a.join(',');"));
    eq(2d, eval("new Map([[NaN,1],[NaN,2],[0,3],[-0,4]]).size;"));
    eq("1,3", eval("Array.from(new Set([1,2]).symmetricDifference(new Set([2,3]))).join(',');"));
    fails("TypeError", () -> eval("new WeakSet([Symbol.for('key')]);"));
    eq(4d, eval("let k=Symbol();new WeakMap([[k,4]]).get(k);"));
    eq("a,,b", eval("'a--b'.split('-').join(',');"));
    eq("-a-b-", eval("'ab'.replaceAll('','-');"));
    eq("a", eval("'\\uFEFFa\\u00A0'.trim();"));
    eq(false, eval("'\\ud800'.isWellFormed();"));
    fails("TypeError", () -> eval("''.concat({toString:String.prototype.toString});"));
    eq("2000-02-29T00:00:00.000Z", eval("new Date(Date.UTC(2000,2,0)).toISOString();"));
    eq(0d, eval("Date.parse(new Date(0).toString());"));
    eq(0d, eval("Date.parse(new Date(0).toUTCString());"));
    eq(-1d, eval("new Date('1969-12-31T23:59:59.999Z').getTime();"));
    eq(2001d, eval("let d=new Date(NaN);d.setUTCFullYear(2001);d.getUTCFullYear();"));
    eq(null, eval("new Date(Infinity).toJSON();"));
    fails("RangeError", () -> eval("new Date(8640000000000001).toISOString();"));
    eq("default", eval("let x={[Symbol.toPrimitive](hint){return hint;}};x+'';"));
    eq(3d, eval("Array.prototype.map=null;new Uint8Array([2]).map(x=>x+1)[0];"));
    eq(
        true,
        eval("let a=[];a.constructor===Array&&''.constructor===String&&(1).constructor===Number;"));
    eq("4,6", eval("Iterator.from([1,2,3]).drop(1).map(x=>2*x).toArray().join(',');"));
    eq(
        1d,
        eval("let n=0;function* g(){try{yield 1;yield 2;}finally{n++;}}g().take(1).toArray();n;"));
    eq("1,2", eval("Iterator.concat([1],new Set([2])).toArray().join(',');"));
    fails("TypeError", () -> eval("Iterator.from([]).windows(0.5);"));
    eq("v1=1000", eval("let a=[];for(let i=0;i<3;i++)a.push(()=>i);`v${a[1]()}=${1_000}`;"));
    eq(1d, eval("function* g(){}let o={[g()]:1};o[String(g())];"));
    eq("x", eval("let s=Symbol();let k={[Symbol.toPrimitive](){return s;}};let o={[k]:'x'};o[s];"));
    eq("ab,AB", eval("'ab AB'.match(/ab/gi).join(',');"));
    eq("b", eval("/(?<letter>b)/.exec('abc').groups.letter;"));
    eq("b-a", eval("'ab'.replace(/(a)(b)/,'$2-$1');"));
    eq(0d, eval("let x=0;try{null[{toString(){x++;}}]++;}catch(e){}x;"));
    eq(3d, eval("Math.max.apply(null,[1,3,2]);"));
    eq(
        7d,
        eval(
            "class A{constructor(x){this.x=x;}f(){return this.x;}}class B extends A{z=2;f(){return"
                + " super.f()+this.z;}}new B(5).f();"));
    eq(
        true,
        eval("class I extends Iterator{next(){return {done:true};}}new I() instanceof Iterator;"));
    fails(
        "ReferenceError",
        () -> eval("class A{}class B extends A{constructor(){this.x=1;super();}}new B();"));
    fails("SyntaxError", () -> eval("new.target;"));
    systemTimeZones();
    eq("2024-02-29", eval("Temporal.PlainDate.from('2024-01-31').add({months:1}).toString();"));
    eq("1969-12-31T23:59:59.999999999Z", eval("new Temporal.Instant(-1n).toString();"));
    eq("PT1.25S", eval("Temporal.Duration.from({seconds:1,milliseconds:250}).toString();"));
    eq(
        true,
        eval(
            "let a=new"
                + " Temporal.ZonedDateTime(0n,'asia/calcutta');a.timeZoneId==='Asia/Calcutta'&&a.equals(new"
                + " Temporal.ZonedDateTime(0n,'Asia/Kolkata'));"));
    eq("23:59:00", eval("new Temporal.ZonedDateTime(0n,'+23:59').toPlainTime().toString();"));
    eq(
        8d,
        eval(
            "Temporal.ZonedDateTime.from('2020-03-08T12:00[America/New_York]').round('day').day;"));
    eq(
        "02:03.23",
        eval(
            "new Intl.DateTimeFormat('en',{minute:'numeric',second:'numeric',fractionalSecondDigits:2,timeZone:'UTC'}).format(123234);"));
    eq(
        "relatedYear",
        eval(
            "new Intl.DateTimeFormat('en-u-ca-chinese',{year:'numeric',timeZone:'UTC'}).formatToParts(0)[0].type;"));
    eq(23d, eval("Temporal.ZonedDateTime.from('2020-03-08T00:00[America/New_York]').hoursInDay;"));
    fails(
        "RangeError",
        () -> eval("Temporal.PlainDate.from({year:2023,month:2,day:29},{overflow:'reject'});"));
    eq(true, eval("function F(){this.ok=(()=>eval('new.target'))()===F;}new F().ok;"));
    eq(
        3d,
        eval(
            "class A{constructor(){this.x=3;}}class B extends"
                + " A{constructor(){super(Object.setPrototypeOf(B,null));}}new B().x;"));
    fails("SyntaxError", () -> eval("({set x(...a){}});"));
    fails(
        "ReferenceError",
        () -> eval("class D extends Object{constructor(){super[super()]}}new D();"));
    fails("SyntaxError", () -> eval("function foo(a=1){let a;}"));
    fails("TypeError", () -> eval("Symbol.prototype.valueOf();"));
    eq("5e-324", eval("Number.MIN_VALUE.toExponential();"));
    eq(true, eval("Date.parse('1997-3-8 1:1:1')===Date.parse('1997-03-08T01:01:01');"));
    fails(
        "TypeError",
        () ->
            eval(
                "let t=function(){}.bind(null);Object.defineProperty(t,'prototype',{get(){throw"
                    + " 42;}});Reflect.construct(Int32Array,[Symbol()],t);"));
    fails("SyntaxError", () -> eval("function f(){eval('super()');} f();"));
    eq(4d, eval("let p=new Proxy({x:3},{get(t,k,r){return Reflect.get(t,k,r)+1;}});p.x;"));
    eq(1d, eval("let o={};Reflect.set(o,'k',1);o.k;"));
    fails("TypeError", () -> eval("Reflect.construct(function(){},[],Array.prototype.map);"));
    fails("TypeError", () -> eval("let v=Proxy.revocable({},{});v.revoke();v.proxy.x;"));
    eq(0d, eval("let t=new Uint8Array([255]);Atomics.add(t,0,1);Atomics.load(t,0);"));
    eq(2d, eval("let t=new Int32Array([2]);Atomics.compareExchange(t,0,2,7);"));
    fails("TypeError", () -> eval("Atomics.wait(new Int32Array(new SharedArrayBuffer(4)),0,0);"));
    var waits = new Realm();
    eq(
        1d,
        waits.run(
            Engine.compile(
                """
                let a=new Int32Array(new SharedArrayBuffer(8)), log='';
                Atomics.waitAsync(a,1,0).value.then(v=>{log+='a'+v});
                Atomics.waitAsync(a,1,0).value.then(v=>{log+='b'+v});
                Atomics.notify(new Int32Array(a.buffer,4),0,1);
                """)));
    waits.drainJobs();
    eq("aok", waits.run(Engine.compile("log;")));
    eq(1d, waits.run(Engine.compile("Atomics.notify(a,1);")));
    waits.drainJobs();
    eq("aokbok", waits.run(Engine.compile("log;")));
    eq("aaff", eval("Uint8Array.fromBase64(Uint8Array.fromHex('aAfF').toBase64()).toHex();"));
    fails("SyntaxError", () -> eval("Uint8Array.fromHex('f');"));
    eq("12345678901234567890", eval("JSON.parse('12345678901234567890',(k,v,c)=>c.source);"));
    eq("[1,2,null]", eval("JSON.stringify([1,JSON.rawJSON('2'),undefined]);"));
    fails("SyntaxError", () -> eval("JSON.parse('[1,]');"));
    fails("TypeError", () -> eval("let x={};x.x=x;JSON.stringify(x);"));
    eq(255d, eval("parseInt(' 0xFF!',16);"));
    eq(-125d, eval("parseFloat('-1.25e2px');"));
    eq("😀#%23", eval("decodeURI(encodeURIComponent('😀')+'#%23');"));
    fails("URIError", () -> eval("decodeURIComponent('%C0%80');"));
    eq(9d, eval("let n=0;try{throw {x:9};}catch({x}){n=x;}n;"));
    eq(5d, eval("new Function('a','return a+1;')(4);"));
    eq("(x)=>x*2", eval("let f=(x)=>x*2;f.toString();"));
    eq("x\\n4", eval("String.raw`x\\n${4}`;"));
    eq(true, eval("delete globalThis.JSON;typeof JSON==='undefined';"));
    eq(2d, eval("let n=0;do{n++;}while(n<2);n;"));
    eq(
        "3ba",
        eval(
            "let s=''; function f(){using a={[Symbol.dispose](){s+='a'}},"
                + " b={[Symbol.dispose](){s+='b'}};return 3} f()+s;"));
    eq(
        12d,
        eval(
            "let n;try{using a={[Symbol.dispose](){throw 1}};throw"
                + " 2}catch(e){n=e.error*10+e.suppressed}n;"));
    eq(
        "ba",
        eval(
            "let s='', d=new"
                + " DisposableStack();d.defer(()=>s+='a');d.defer(()=>s+='b');d.move().dispose();s;"));
    fails("RangeError", () -> eval("Intl.getCanonicalLocales('de-1996-1996');"));
    fails("RangeError", () -> eval("Intl.getCanonicalLocales('no-nyn');"));
    eq("en-US", eval("Intl.getCanonicalLocales(['en-us','en-US']).join();"));
    eq(
        "1,234.50",
        eval("new Intl.NumberFormat('en-US',{minimumFractionDigits:2}).format(1234.5);"));
    eq(
        "-1.2",
        eval(
            "new Intl.NumberFormat('en',{roundingMode:'halfEven',maximumFractionDigits:1}).format(-1.25);"));
    eq(
        "12.34E-6",
        eval("new Intl.NumberFormat('en',{notation:'engineering'}).format(0.00001234);"));
    eq("0", eval("new Intl.NumberFormat('en',{signDisplay:'negative'}).format(-0.0001);"));
    eq("9.9K", eval("new Intl.NumberFormat('en-US',{notation:'compact'}).format(9876);"));
    eq("1,23,45,678", eval("new Intl.NumberFormat('en-IN').format(12345678);"));
    eq(
        "9,007,199,254,740,992–9,007,199,254,740,993",
        eval("new Intl.NumberFormat('en').formatRange('9007199254740992','9007199254740993');"));
    eq("一二三", eval("new Intl.NumberFormat('en-u-nu-hanidec').format(123);"));
    eq(
        true,
        eval(
            "let obj=Object.create(Intl.NumberFormat.prototype);Intl.NumberFormat.call(obj,'en')===obj"
                + " && obj.format(1)==='1';"));
    eq("zh-Hant-TW-u-nu-latn", eval("new Intl.Locale('zh-TW-u-nu-latn').maximize().toString();"));
    eq("en", eval("new Intl.Locale('en-Latn-US').minimize().toString();"));
    eq(1d, eval("new Intl.Locale('en-US',{firstDayOfWeek:1}).getWeekInfo().firstDay;"));
    eq("ltr", eval("new Intl.Locale('ar-Latn').getTextInfo().direction;"));
    eq(true, eval("new Intl.Locale('en-US').getTimeZones().includes('America/New_York');"));
    fails("RangeError", () -> eval("new Intl.Locale('en',{variants:'fonipa-FONIPA'});"));
    eq(
        "-0:03:04.12",
        eval(
            "new Intl.DurationFormat('en',{style:'digital',fractionalDigits:2}).format('-PT3M4.129S');"));
    eq(
        "0:00:01.000000001",
        eval("Temporal.Duration.from('PT1.000000001S').toLocaleString('en',{style:'digital'});"));
    eq("second", eval("new Intl.DurationFormat('en').formatToParts({seconds:2})[0].unit;"));
    eq("now", eval("new Intl.RelativeTimeFormat('en',{numeric:'auto'}).format(0,'seconds');"));
    eq("za 2 dni", eval("new Intl.RelativeTimeFormat('pl').format(2,'day');"));
    eq("a, b, & c", eval("new Intl.ListFormat('en',{style:'short'}).format(['a','b','c']);"));
    eq(
        true,
        eval(
            "let g=Object.groupBy([1,2,3],n=>n===2?'__proto__':'x');Object.getPrototypeOf(g)===null&&g.x.length===2&&g.__proto__[0]===2;"));
    eq(2d, eval("let k={};Map.groupBy([1,2],()=>k).get(k).length;"));
    eq("1.00e+3", eval("(999.75).toPrecision(3);"));
    eq("<a href=\"a&quot;b\">x</a>", eval("'x'.link('a\"b');"));
    eq(
        true,
        eval(
            "let o={};o.__defineGetter__('answer',()=>42);o.answer===42&&Object.getPrototypeOf(o)===o.__proto__;"));
    eq(0d, eval("'ä'.localeCompare('a\\u0308');"));
    fails("TypeError", () -> eval("'test'.includes(/t/);"));
    fails("TypeError", () -> eval("Object.setPrototypeOf(Object.prototype,{});"));
    fails("TypeError", () -> eval("Object.freeze(new Int32Array(2));"));
    eq("group", eval("new Intl.NumberFormat('en-US').formatToParts(1234.5)[1].type;"));
    fails("RangeError", () -> eval("new Intl.NumberFormat('en',{maximumFractionDigits:-1});"));
    eq(
        260d,
        eval(
            "let a=new"
                + " Uint8Array([4]);a.constructor={[Symbol.species]:Uint16Array};a.map(x=>x+256)[0];"));
    eq("1,2", eval("new Uint8Array([1,2]).toLocaleString('en-US');"));
    eq(
        "2024-03-10T00:00:00Z",
        eval("new Date('2024-03-10T00:00:00Z').toTemporalInstant().toString();"));
    eq(
        "P1D",
        eval(
            "let t=Temporal.ZonedDateTime.from('2024-03-10T00:00[America/New_York]');t.until(t.add({hours:23}),{largestUnit:'day'}).toString();"));
    eq("ce", eval("Temporal.PlainDate.from('1872-12-31[u-ca=japanese]').era;"));
    eq(1e21, eval("Temporal.Duration.from({nanoseconds:1e21}).nanoseconds;"));
    eq("PT1000000000000S", eval("Temporal.Duration.from({nanoseconds:1e21}).toString();"));
    eq(
        0d,
        eval(
            "Temporal.Duration.from({nanoseconds:1e21}).subtract({nanoseconds:1e21}).nanoseconds;"));
    fails("RangeError", () -> eval("Temporal.Duration.from({nanoseconds:1e25});"));
    eq("M06L", eval("Temporal.PlainDate.from('1987-07-26[u-ca=chinese]').monthCode;"));
    eq(1d, eval("Temporal.PlainDate.from('2027-02-06[u-ca=chinese]').dayOfYear;"));
    eq(1d, eval("Temporal.PlainDate.from('2030-02-03[u-ca=chinese]').dayOfYear;"));
    eq(30d, eval("Temporal.PlainMonthDay.from({calendar:'hebrew',monthCode:'M05L',day:31}).day;"));
    eq(1d, eval("1 <!-- ignored\n --> ignored too\n;"));
    eq(34447360d, eval("Date.UTC(1970,0,213503982336,0,0,0,-18446744073709552000);"));
    eq("aς", eval("'AΣ'.toLowerCase();"));
    eq(
        "1,2,3,0",
        eval("let a=new Uint8Array(4);try{a.setFromBase64('AQIDBA===')}catch(e){}a.join(',');"));
    fails(
        "SyntaxError",
        () -> eval("Uint8Array.fromBase64('A#',{lastChunkHandling:'stop-before-partial'});"));
    eq("sr-Latn", eval("Intl.getCanonicalLocales('sh')[0];"));
    eq("en-t-k0-qwertz-m0-din", eval("Intl.getCanonicalLocales('en-t-m0-din-k0-qwertz')[0];"));
    eq("Buddhist Calendar", eval("new Intl.DisplayNames('en',{type:'calendar'}).of('buddhist');"));
    eq("few", eval("new Intl.PluralRules('ar').select(3);"));
    eq(true, eval("new Intl.Collator('en',{numeric:true}).compare('9','10')<0;"));
    eq(true, eval("new Intl.Collator('en',{collation:'emoji'}).compare('😀','😃')<0;"));
    eq(true, eval("let s=new Intl.Segmenter().segment('ab');s.containing(0)!==s.containing(0);"));
    eq("2.1.1970", eval("Intl.DateTimeFormat('de',{timeZone:'UTC'}).format(86400000);"));
    eq(1d, eval("let n=0,o={x:4},key={toString(){n++;return 'x'}};o[key]++;n;"));
    eq(
        6d,
        eval(
            "let p={get x(){return this.y}},o={__proto__:p,y:6,m(){return ()=>super.x}};o.m()();"));
    fails("ReferenceError", () -> eval("let o={m(){delete super.x}};o.m();"));
    fails("TypeError", () -> eval("Date.prototype.toLocaleString.call({});"));
    eq(
        "5784-M01-1",
        eval(
            "let d=Temporal.PlainDate.from('2023-09-16').withCalendar('hebrew');[d.year,d.monthCode,d.day].join('-');"));
    eq(
        "2023-09-12[u-ca=coptic]",
        eval(
            "Temporal.PlainDate.from({year:1739,month:13,day:6,calendar:'coptic'}).add({days:1}).toString();"));
    eq("reiwa", eval("new Temporal.PlainDate(2019,5,1,'japanese').era;"));
    eq("islamic-civil", eval("new Temporal.PlainDate(2020,1,1,'islamicc').calendarId;"));
    eq(3d, eval("let n=0;outer:while(true){n=3;break outer;}n;"));
    eq(8d, eval("let x=8;switch(x){case 8:let x=4;break;}x;"));
    fails("SyntaxError", () -> eval("class A{m(x=1){'use strict';}}"));
    fails("SyntaxError", () -> eval("class A{x=()=>arguments}"));
    fails("SyntaxError", () -> eval("class A{m(){super()}}"));
    fails("SyntaxError", () -> eval("const x=07n;"));
    eq(true, eval("/(?i-:hello)/.test('HELLO');"));
    fails("SyntaxError", () -> Engine.compile("/(?s-s:a)/;"));
    fails("SyntaxError", () -> Engine.compile("/" + (char) 92 + "p{ASCII=Y}/u;"));
    fails("SyntaxError", () -> Engine.compile("/(?<2x>a)/;"));
    eq(
        "2,6,8,4",
        eval(
            "let a=[2];function read(o,i){return o[i]}let"
                + " b=[read(a,-0)];Object.defineProperty(a,'0',{get(){return"
                + " 6},configurable:true});b.push(read(a,0));delete"
                + " a[0];Array.prototype[0]=8;b.push(read(a,0),read({'-1':4},-1));b.join(',');"));
    eq("z", eval("'az'[1];"));
    eq(7d, eval("let a=new Uint8Array([7]);a[0];"));
    eq("1,2", eval("function f(){return [...arguments].join();}f(1,2);"));
    eq(
        "[object Arguments]",
        eval("function f(){return Object.prototype.toString.call(arguments);}f();"));
    fails("TypeError", () -> eval("function f(){'use strict';return arguments.callee;}f();"));
    eq(true, eval("function f(){return arguments.callee===f;}f();"));
    eq(4d, eval("let x=1;(x)+=3;x;"));
    eq(5d, eval("let obj={};for(obj.x of [4,5]){}obj.x;"));
    fails("SyntaxError", () -> strict("f()=1;"));
    fails("SyntaxError", () -> strict("for(f() of []){}"));
    eq(
        "ReferenceError",
        eval("class C extends Object{constructor(){}}try{new C()}catch(e){e.name;}"));
    eq(
        "TypeError",
        eval("class C extends Object{constructor(){return 3;}}try{new C()}catch(e){e.name;}"));
    eq(4d, eval("class C{\\u0067et\nx=4;}new C().x;"));
    eq(true, eval("class C{#x;static has(v){return #x in v;}} C.has(new C())&&!C.has({});"));
    eq(true, eval("class C{get #x(){throw 1;} has(){return #x in this;}} new C().has();"));
    fails("TypeError", () -> eval("class C{#x;check(){return #x in 1;}}new C().check();"));
    fails("SyntaxError", () -> eval("class C{#x;f(){delete (this.#x);}}"));
    fails("SyntaxError", () -> eval("class C{#x;f(){return super.#x;}}"));
    fails("SyntaxError", () -> eval("class C{get #x(){} static set #x(v){}}"));
    eq(
        "abab",
        eval(
            "let s=''; for(let i=0;i<2;i++){try{try{continue;}finally{s+='a'}}finally{s+='b'}}s;"));
    eq(2d, eval("function f(){while(true){try{return 1;}finally{break;}}return 2;}f();"));
    eq(3d, eval("let x=0;try{while(true){try{break;}finally{x++;}}throw 2;}catch(e){x+=e;}x;"));
    eq(1d, eval("let x=0;while(true){try{throw 1;}finally{x++;break;}}x;"));
    eq("xx", eval("let s='',o={[Symbol.dispose](){s+='x'}};for(using r of [o,o]){continue;}s;"));
    eq("x", eval("let s='';for(using of={[Symbol.dispose](){s+='x'}};;)break;s;"));
    eq(6d, eval("6;{using x=null;}"));
    fails("SyntaxError", () -> eval("using x=null;"));
    fails("SyntaxError", () -> eval("for(using x in {}){}"));
    eq(
        1d,
        eval(
            "let n=0;function* g(){try{yield 1;}finally{n++;}}function f(){for(let x of g())return"
                + " x;}f();n;"));
    eq(
        7d,
        eval(
            "function* g(){try{yield 1;}finally{throw 3;}}try{for(let x of g())throw"
                + " 7;}catch(e){e;}"));
    eq(
        1d,
        eval(
            "let n=0;function* g(){try{yield undefined;}finally{n++;}}try{let"
                + " [x=missing]=g();}catch(e){}n;"));
    eq(
        2d,
        eval(
            "let n=0; a:b:for(let x of [1,2]){switch(x){case 1:n++;continue a;}n++;continue"
                + " b;}n;"));
    fails("SyntaxError", () -> eval("for(let x of []){var x;}"));
    fails("ReferenceError", () -> eval("let x=[1];for(let x of x){}"));
    eq(Engine.UNDEFINED, eval("42;for(let x of []){}"));
    eq(
        2d,
        new Realm().runModule("a", id -> "f(); export default function f(){f=2;}").get("default"));
    eq(
        "default",
        new Realm()
            .runModule(
                "a", id -> "import f from 'a';export const n=f.name; export default function(){}")
            .get("n"));
    fails("SyntaxError", () -> new Realm().runModule("a", id -> "var f; function f(){}"));
    var stars =
        Map.of(
            "a",
            "export * from 'b';export * from 'c';",
            "b",
            "export let x=1;export default 4;export let y=2;",
            "c",
            "export let x=3;");
    eq(Map.of("y", 2d), new Realm().runModule("a", stars::get));
    fails(
        "SyntaxError",
        () ->
            new Realm()
                .runModule(
                    "main", id -> id.equals("main") ? "import {x} from 'a';" : stars.get(id)));
    var reexport =
        Map.of(
            "a",
            "export * as b from 'b';",
            "b",
            "export default 4;export const y=2;",
            "main",
            "import f,{y} from 'b';import {b} from 'a';export default f+y+b.y;");
    eq(8d, new Realm().runModule("main", reexport::get).get("default"));
    var deferred =
        Map.of(
            "a",
            "import defer * as ns from 'b';import defer * as again from 'b'; export const"
                + " ok=ns===again && ns.then===undefined && globalThis.runs===undefined && ns.x===1"
                + " && again.x===1 && globalThis.runs===1;",
            "b",
            "globalThis.runs=(globalThis.runs||0)+1;export const x=globalThis.runs;export let"
                + " then=1;");
    eq(true, new Realm().runModule("a", deferred::get).get("ok"));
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
    eq("12[12]", new Realm().runModule("a", dataModules::get).get("default"));
    fails(
        "SyntaxError",
        () -> new Realm().runModule("a", id -> "import 'x' with {type:'text','type':'json'};"));
    var quoted =
        Map.of(
            "a",
            "import {'*' as value,if as n} from 'b';export default value+n;",
            "b",
            "let x=20,y=22;export {x as '*',y as if};");
    eq(42d, new Realm().runModule("a", quoted::get).get("default"));
    fails("SyntaxError", () -> new Realm().runModule("a", id -> "import {x as eval} from 'a';"));
    eq(true, eval("Object(2n)+3n===5n && Object(10n).toString(2)==='1010';"));
    eq(0d, eval("let n=0;try{Symbol()*{valueOf(){n++;return 1;}}}catch(e){}n;"));
    eq("1e-7,0.000001,100000000000000000000,1e+21", eval("[1e-7,1e-6,1e20,1e21].join();"));
    eq(1d, eval("({.5:1})['0.5'];"));
    fails("SyntaxError", () -> Engine.compile("/(?<a>.)\\k<b>/u;"));
    fails("SyntaxError", () -> Engine.compile("/(?<=x)+/;"));
    fails("SyntaxError", () -> Engine.compile("/x{10,3}/;"));
    fails("SyntaxError", () -> Engine.compile("/[a-\\d]/u;"));
    eq(true, eval("/\\k<a>(?<a>x)/.test('x');"));
    eq(true, eval("/\\0/u.test(String.fromCharCode(0));"));
    eq(true, eval("/ς/i.test('σ') && !/k/i.test('K') && /k/iu.test('K');"));
    eq("x", eval("let x; x ??= ()=>0; x.name;"));
    eq("", eval("let k=Symbol(); ({[k](){}})[k].name;"));
    eq("ab", eval("let obj={... 'ab'};obj[0]+obj[1];"));
    fails("TypeError", () -> eval("class C { static ['prototype'](){} }"));
    eq(4d, eval("class C { #x=4; y=eval('this.#x'); } new C().y;"));
    fails("SyntaxError", () -> eval("class C { #x=4; y=(0,eval)('this.#x'); } new C();"));
    fails("SyntaxError", () -> eval("class C { static y=eval('arguments'); }"));
    eq(1d, eval("let x=1; function f(read=()=>x){var x=2;return read()} f();"));
    eq(7d, eval("function f(x=3, read=()=>x){var x; ++x; return read()+x} f();"));
    eq(6d, eval("let x,y; for(x=0,y=0; x,y<3; ++y,x+=2){} x;"));
    fails("SyntaxError", () -> eval("for(false;false){}"));
    fails("SyntaxError", () -> eval("let x=0; x\n++;"));
    fails("SyntaxError", () -> eval("let x=0; ({x=1});"));
    eq(
        8d,
        eval(
            "function* g(){yield* {[Symbol.iterator](){return this},next(){return"
                + " {value:1}},return(x){return {value:x+1,done:true}}};return 0}let"
                + " i=g();i.next();i.return(7).value;"));
    eq(3d, eval("function* g(){yield* [1,2];return 0}let i=g();i.next();i.return(3).value;"));
    eq("C", eval("let C=class {static id=this.name};C.id;"));
    eq("x", eval("class C{ ['x']=()=>1 }new C().x.name;"));
    eq(
        true,
        eval(
            "let read;class A{}class B extends (read=()=>B,A){}let"
                + " saved=B;B=null;read()===saved;"));
    eq(2d, eval("function f(){return 1} let x=f();function f(){return 2} x;"));
    fails("SyntaxError", () -> strict("{function f(){} function f(){}}"));
    eq(
        false,
        eval(
            "function f(){} f.prototype;"
                + " Object.getOwnPropertyDescriptor(f,'prototype').configurable;"));
    eq(
        true,
        eval(
            "class B{} class C extends B{constructor(){let"
                + " f=()=>this;(()=>super())();this.ok=f()===this}}new C().ok;"));
    fails(
        "TypeError",
        () ->
            eval(
                "class B{constructor(o){return o}}class C extends B{#x;}let o={};new C(o);new"
                    + " C(o);"));
    eq(
        4d,
        eval(
            "let x;class B{constructor(){return new"
                + " Proxy({},{defineProperty(o,k,d){x=d.value;return true}})}}class C extends"
                + " B{y=4}new C();x;"));
    eq(
        8d,
        eval(
            "function inc(_,ctx){return {init:x=>x+1}} function twice(f){return function(){return"
                + " 2*f.call(this)}} class C{@inc accessor x=3; @twice getX(){return this.x}}new"
                + " C().getX();"));
    eq(
        "C",
        eval(
            "function tag(value,ctx){ctx.addInitializer(function(){this.tag=ctx.name})}@tag class"
                + " C{} C.tag;"));
    eq(
        2d,
        eval(
            "let read;function inspect(_,ctx){read=ctx.access.get}class C{@inspect #x=2}read(new"
                + " C());"));
    fails("TypeError", () -> eval("function bad(){return 3}@bad class C{}"));
    eq("X", eval("const X=(class {});X.name;"));
    // Only strict code has tail calls, so sloppy recursion this deep runs out of stack.
    eq(1d, strict("function f(n){return n?g(n-1):1}function g(n){return f(n)} f(10000);"));
    fails(
        "RangeError",
        () -> eval("function f(n){return n?g(n-1):1}function g(n){return f(n)} f(10000);"));
    eq(
        2d,
        eval("function fail(){throw 1}function f(){try{return fail()}catch(e){return e+1}}f();"));
    eq(3d, eval("function g(){return 1}function f(){try{return g()}finally{return 3}}f();"));
    fails(
        "Cancelled",
        () ->
            Realm.builder()
                .budget(1000)
                .build()
                .run(Engine.compile("function f(){return f()} f()")));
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
    eq(true, liveImports.run(Engine.compile("seen;")));
    eq("number", eval("globalThis.added=1;added++;typeof added;"));
    fails(
        "ReferenceError",
        () -> strict("globalThis.removed=1;delete globalThis.removed;removed=2;"));
    eq(2d, eval("globalThis.removed=1;delete globalThis.removed;removed=2;globalThis.removed;"));
    var importsRealm =
        Realm.builder().modules(id -> "export function toString(){return 'ok'}").build();
    importsRealm.run(
        Engine.compile("var seen;eval(\"import('value')\").then(m=>seen=String(m));", "main"));
    importsRealm.drainJobs();
    eq("ok", importsRealm.run(Engine.compile("seen;")));
    fails("SyntaxError", () -> Engine.compile("im" + (char) 92 + "u0070ort('file')"));
    eq(true, eval("class W extends WeakRef{}let o={};new W(o).deref()===o;"));
    eq(true, eval("class B extends ArrayBuffer{}new B(3).slice(1) instanceof B;"));
    eq("4.20e+1", eval("class N extends Number{}new N(42).toExponential(2);"));
    eq(
        6d,
        eval(
            "class G extends (function*(){}).constructor{}let g=new G('a','yield"
                + " a*2');g(3).next().value;"));
    eq(3d, eval("#!js\nlet ࢏=3;࢏;"));
    fails("SyntaxError", () -> eval("({true});"));
    fails("SyntaxError", () -> eval("async (a=await=>0)=>0;"));
    fails("SyntaxError", () -> eval("do\nwhile(false)"));
    eq(true, eval("1 instanceof {[Symbol.hasInstance](x){return x===1}}"));
    eq("function", eval("let Array; typeof globalThis.Array;"));
    eq(
        false,
        eval("var declared; Object.getOwnPropertyDescriptor(globalThis,'declared').configurable;"));
    eq(
        true,
        eval(
            "function F(){this.fn=()=>new.target} function G(){}"
                + " Reflect.construct(F,[],G).fn()===G;"));
    eq(true, eval("function F(){this.t=eval('new.target')} new F().t===F;"));
    fails("SyntaxError", () -> eval("for(let x=1 in {};false;){}"));
    eq(1d, eval("for(let x=(1 in {});x;){} 1;"));
    eq(3d, eval("let x={a:3,b(){return this.a}};(x?.b)?.();"));
    eq(4d, eval("let x={set a(v){this.b=v}}, y={__proto__:x,f(){super.a=4}};y.f();y.b;"));
    eq(2d, strict("Object.defineProperty(Number.prototype,'n',{get(){return this}}); (2).n;"));
    eq(
        "object",
        eval("Object.defineProperty(Number.prototype,'n',{get(){return this}}); typeof (2).n;"));
    fails("TypeError", () -> strict("Math.PI=0;"));
    eq(Math.PI, eval("Math.PI=0;Math.PI;"));
    String byteImport = "import data from 'bytes' with {type:'bytes'};";
    eq(
        195d,
        new Realm()
            .runModule(
                "main", id -> id.equals("main") ? byteImport + "export default data[0];" : "é")
            .get("default"));
    for (String write :
        List.of("data[0]=0", "new DataView(data.buffer).setUint8(0,1)", "data.buffer.transfer()"))
      fails(
          "TypeError",
          () -> new Realm().runModule("main", id -> id.equals("main") ? byteImport + write : "a"));
    eq("object", eval("typeof Object.getPrototypeOf(async function*(){})"));
    eq(Engine.UNDEFINED, eval("(s=>s[0])`\\01`"));
    eq("[)]", eval("((a= `${/[)]/.source}`)=>a)()"));
    eq(
        true,
        eval(
            "let item={done:false,get value(){throw 1}},it={[Symbol.iterator](){return"
                + " this},next(){return item}};function* f(){yield* it} f().next()===item;"));
    eq("a", eval("let s='',obj={a:1,b:2};for(let k in obj){delete obj.b;s+=k} s;"));
    eq(Engine.UNDEFINED, eval("do{try{39}finally{break}}while(false)"));
    fails("ReferenceError", () -> eval("switch(0){default:let x=1;} x;"));
    fails("ReferenceError", () -> strict("x=(globalThis.x=1);"));
    eq(3d, eval("let x; x=(globalThis.x=1)+2;x;"));
    eq(
        true,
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
            .get("default"));
    var siblings =
        Map.of(
            "root",
            "import 'wait'; import 'sibling'; export default globalThis.log;",
            "wait",
            "globalThis.log='a';await 0;globalThis.log+='c';",
            "sibling",
            "globalThis.log+='b';");
    eq("abc", new Realm().runModule("root", siblings::get).get("default"));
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
    eq("lab", new Realm().runModule("root", cycle::get).get("default"));
    eq(true, eval("/^\\p{scx=Grek}+$/u.test('·')"));
    eq(false, eval("/^\\p{Script=Greek}+$/u.test('·')"));
    eq(true, eval("/[\\p{Script=Sidetic}]/u.test(String.fromCodePoint(0x10940))"));
    eq(true, eval("/\\p{General_Category=Letter}/u.test('λ')"));
    fails("SyntaxError", () -> eval("/[a-\\p{Hex}]/u"));
    eq("M04L", eval("new Temporal.PlainDate(2020,5,23,'chinese').monthCode;"));
    eq(13d, eval("new Temporal.PlainDate(2023,3,23,'dangi').monthsInYear;"));
    eq(
        0d,
        eval(
            "let d=Temporal.PlainDate.from('2021-01-31');d.until('2021-02-28',{largestUnit:'month'}).months;"));
    eq(
        2d,
        eval(
            "let d=Temporal.PlainDate.from('2021-01-01');d.until('2021-02-23',{smallestUnit:'month',roundingMode:'halfExpand'}).months;"));
    eq(
        1.5d,
        eval("Temporal.Duration.from('P45D').total({unit:'months',relativeTo:'2021-01-01'});"));
    eq(
        23d,
        eval(
            "Temporal.Duration.from('P1D').total({unit:'hours',relativeTo:'2021-03-14T00:00[America/New_York]'});"));
    eq(-125d, eval("Temporal.Instant.from('1970-01-01T00+00:00:00.125').epochMilliseconds;"));
    eq(
        "12/30/2011",
        eval(
            "Temporal.PlainDate.from('2011-12-30').toLocaleString('en-US',{timeZone:'Pacific/Apia'});"));
    eq(
        "1969",
        eval(
            "new Intl.DateTimeFormat('en-US',{year:'numeric',timeZone:'America/New_York'}).format(Temporal.Instant.from('1970-01-01T00Z'));"));
    eq(
        "1,a,2,x",
        eval("Iterator.zip([[1,2],['a']],{mode:'longest',padding:[0,'x']}).toArray().join();"));
    eq("a2", eval("Iterator.zipKeyed({x:['a'],y:[2]}).map(v=>v.x+v.y).join();"));
    fails("TypeError", () -> eval("Iterator.zip([[1],[]],{mode:'strict'}).next();"));
    eq(true, eval("Iterator.from([1,2,3]).includes(3,2);"));
    eq(
        "true,false",
        eval(
            "let f=new FinalizationRegistry(()=>{}),"
                + " token={};f.register({},null,token);f.register(Symbol(),1,token);[f.unregister(token),f.unregister(token)].join();"));
    fails("TypeError", () -> eval("let o={};new FinalizationRegistry(()=>{}).register(o,o);"));
    eq(
        "ok",
        eval("let m='abc'.matchAll(/./g);RegExp.prototype.exec=()=>['ok'];m.next().value[0];"));
    eq(
        true,
        eval(
            "Object.getPrototypeOf(Object.getPrototypeOf(''[Symbol.iterator]()))===Iterator.prototype;"));
    eq(
        43d,
        eval(
            "const r=new ShadowRealm();"
                + " r.evaluate('globalThis.x=42');r.evaluate('f=>f(x)')(n=>n+1);"));
    fails("TypeError", () -> eval("new ShadowRealm().evaluate('()=>({})')();"));
    fails("TypeError", () -> eval("new ShadowRealm().evaluate('o=>1')({});"));
    String shadowDeclaration =
        "const r=new ShadowRealm();r.evaluate('function f(){}');r.evaluate('typeof f');";
    eq("function", eval(shadowDeclaration));
    eq("undefined", strict(shadowDeclaration));
    eq(
        true,
        strict(
            "let ok=false;try{Function('eval=1')}catch(e){ok=SyntaxError.prototype.isPrototypeOf(e)}ok;"));
    fails("ReferenceError", () -> strict("(0,eval)('unboundName=2');"));
    fails("SyntaxError", () -> strict("Function('010');"));
    eq(8d, eval("Function('return 010')();"));
    fails("SyntaxError", () -> eval("Function('for (x => 0 in 1;;) break;');"));
    fails("TypeError", () -> strict("delete 'abc'[0];"));
    eq("undefined", strict("(0,eval)('var hidden=1');typeof hidden;"));
    eq("number", eval("(0,eval)('var hidden=1');typeof hidden;"));
    fails("SyntaxError", () -> strict("new ShadowRealm().evaluate('var public=1');"));
    eq(
        1d,
        eval(
            "let n=0;Iterator.from(new Proxy({next(){}},{getPrototypeOf(t){n++;return"
                + " null;}}));n;"));
    fails("SyntaxError", () -> strict("new ShadowRealm().evaluate('with({}){}');"));
    fails(
        "Cancelled",
        () ->
            Realm.builder()
                .budget(500)
                .build()
                .run(Engine.compile("new ShadowRealm().evaluate('while(true){}');")));
    var asyncArray = new Realm();
    asyncArray.run(
        Engine.compile(
            "let result;Array.fromAsync([Promise.resolve(1),2],async(x,i)=>x+i).then(a=>result=a.join());"));
    asyncArray.drainJobs();
    eq("1,3", asyncArray.run(Engine.compile("result;")));
    eq(
        true,
        eval(
            "function capture(){return new Error('test');}capture().stack.includes('at"
                + " capture');"));
    eq("custom", eval("let e=new TypeError();e.stack='custom';e.stack;"));
    fails("TypeError", () -> eval("new Error().stack=3;"));
    eq(true, eval("let s=Symbol('a');Object(s)[Symbol.toPrimitive]()===s;"));
    eq("ba", eval("'ab'.replace(/(?<α>a)(?<β>b)/u,'$<β>$<α>');"));
    eq("b", eval("/(?<x>a)|(?<x>b)/.exec('b').groups.x;"));
    eq("bbb", eval("/(?<=(b+))c/.exec('abbbc')[1];"));
    eq(true, eval("/^(?:a|(b))+\\1$/.test('ba');"));
    eq(1d, eval("let r=/./; r.test('a'); r.exec('😀')[0].length;"));
    eq(true, eval("/[\\u0390]/iu.test('\\u1fd3');"));
    eq("a", eval("/(a)/.test('bat');RegExp.$1;"));
    eq("b", eval("let r=/a/; r.compile('b'); r.exec('abc')[0];"));
    eq(0d, eval("let r=/./gu; r.lastIndex=1; r.exec('😀').index;"));
    eq("\\x61\\x2d\\.", eval("RegExp.escape('a-.');"));
    eq(true, eval("/[\\d-a]/.test('-');"));
    eq(false, eval("/x$/.test('x\\n');"));
    fails("SyntaxError", () -> eval("new RegExp('(?<x>a)(?:(?<x>b)|c)');"));
    eq(
        "1,2,1,2,1,2",
        eval(
            "let a=new Uint8Array([1,2,3,4,5,6]);a.constructor={[Symbol.species]:function(n){return"
                + " new Uint8Array(a.buffer,2,n);}};a.slice(0,4);a.join();"));
    eq(
        7d,
        eval(
            "RegExp.prototype[Symbol.search].call({lastIndex:0,exec(){return {index:7}}},'abc');"));
    eq(true, eval("/^[[a-z]--[aeiou]]+$/v.test('bcdf');"));
    eq(false, eval("/^[^s]$/iv.test('ſ');"));
    eq("abc", eval("/[\\q{a|abc}]/v.exec('abc')[0];"));
    eq(true, eval("/^\\p{RGI_Emoji}$/v.test('👩‍🚀');"));
    fails("SyntaxError", () -> eval("/[a&&b--c]/v;"));
    anchoredSearches();
    deepMatches();
    eq(
        "PT2H0S",
        eval(
            "Temporal.Duration.from('PT1H59M59.9S').toString({fractionalSecondDigits:0,roundingMode:'ceil'});"));
    eq(
        -3600000d,
        eval(
            "new Temporal.Instant(-1n).round({smallestUnit:'hour',roundingMode:'trunc'}).epochMilliseconds;"));
    eq(
        0d,
        eval(
            "Temporal.Instant.from('1970-01-01T23:59:59.999999999+23:59:59.999999999').epochMilliseconds;"));
    eq(
        "-07:00",
        eval(
            "Temporal.PlainDateTime.from('2021-01-01').toZonedDateTime('2021-08-19T17:30-07:00').timeZoneId;"));
    fails("RangeError", () -> eval("Temporal.PlainTime.from('0229');"));
    fails("RangeError", () -> eval("new Temporal.PlainDate(2024,3,1,'İSO8601');"));
    fails("TypeError", () -> eval("Temporal.PlainDate.from({month:1,monthCode:'M02',day:1});"));
    eq(
        "P12M29D",
        eval(
            "Temporal.PlainDate.from({year:5784,monthCode:'M05L',day:30,calendar:'hebrew'}).until({year:5785,monthCode:'M06',day:29,calendar:'hebrew'},{largestUnit:'year'}).toString();"));
    fileChecks();
    typedCalls();
    SpecializationChecks.run();
    OptimizedChecks.run();
    SloppyChecks.run();
    // Exercise a jump spanning several generated methods in both directions.
    eq(200d, eval("let total=0;while(total<200){" + "total=total+1;".repeat(100) + "}total;"));
    var eager = Realm.builder().budget(1000).execution(ExecutionMode.EAGER).build();
    var loop =
        eager.run(Engine.compile("(function(n){let i=0;while(i<10){n=n+i;i=i+1;}return n;});"));
    eq(46d, eager.call(loop, 1));
    eq("x0123456789", eager.call(loop, "x"));
    // Only the call with a string needed a frame.
    eq(1L, framed(eager));
    var literals = Realm.builder().budget(1000).execution(ExecutionMode.EAGER).build();
    var local =
        literals.run(
            Engine.compile("(function(n){const a={x:n,y:3};const b=a;b.x=a.x+a.y;return a.x;});"));
    eq(7d, literals.call(local, 4));
    eq(0L, framed(literals));
    eq("a3", literals.call(local, "a"));
    var missing = literals.run(Engine.compile("(function(n){const a={x:n};return a.y;});"));
    eq(Engine.UNDEFINED, literals.call(missing, 1));
    eq(1L, framed(literals));
    var early = literals.run(Engine.compile("(function(n){return x;let x=n;});"));
    fails("ReferenceError", () -> literals.call(early, 1));
    var constant = literals.run(Engine.compile("(function(n){const x=n;x=2;return x;});"));
    fails("TypeError", () -> literals.call(constant, 1));
    var shapes = new Realm();
    var read = shapes.run(Engine.compile("(function(o){return o.x;});"));
    var obj = shapes.run(Engine.compile("let item={x:1,y:2};item;"));
    for (int k = 0; k < 4; k++) eq(1d, shapes.call(read, obj));
    eq(true, shapes.diagnostics().get("propertyCacheHits") > 0);
    // Keep a separate guard per property read when reusing method references in one chunk.
    var pair = shapes.run(Engine.compile("(function(o){return o.x + o.y;});"));
    eq(3d, shapes.call(pair, obj));
    long hits = shapes.diagnostics().get("propertyCacheHits");
    eq(3d, shapes.call(pair, obj));
    eq(hits + 2, shapes.diagnostics().get("propertyCacheHits"));
    shapes.run(Engine.compile("item.x=3;"));
    eq(5d, shapes.call(pair, obj));
    for (int k = 0; k < 4; k++) eq(3d, shapes.call(read, obj));
    var readY = shapes.run(Engine.compile("(function(o){return o.y;});"));
    eq(2d, shapes.call(readY, obj));
    eq(3d, shapes.call(read, obj));
    eq(9d, shapes.call(read, shapes.run(Engine.compile("({y:0,x:9});"))));
    shapes.run(Engine.compile("delete item.x;"));
    eq(Engine.UNDEFINED, shapes.call(read, obj));
    shapes.run(Engine.compile("Object.defineProperty(item,'x',{get:function(){return 7;}});"));
    for (int k = 0; k < 5; k++) eq(7d, shapes.call(read, obj));
    var hot = new Realm();
    var square = hot.run(Engine.compile("(function(x){return x*x;});"));
    // The 64th call specializes the function, and later calls need no frame.
    for (int k = 0; k < 64; k++) eq(9d, hot.call(square, 3));
    eq(64L, framed(hot));
    eq(9d, hot.call(square, 3));
    eq(64L, framed(hot));
    var nestedCall = eager.run(Engine.compile("function twice(x){return x+x;} twice(3);"));
    eq(6d, nestedCall);
    // The script's top level runs in baseline, where a call takes a frame.
    eq(2L, framed(eager));
    for (String op : List.of("+", "-", "*", "/", "%", "<", "<=", ">", ">=")) {
      var js = Engine.compile("(function(x,y){return x" + op + "y;});");
      var base = Realm.builder().budget(1000).execution(ExecutionMode.BASELINE).build();
      var ref = base.run(js);
      var fast = eager.run(js);
      long before = framed(eager);
      for (double x : new double[] {0d, -0d, Double.NaN, Double.POSITIVE_INFINITY, -2.5})
        eq(base.call(ref, x, 0), eager.call(fast, x, 0));
      eq(before, framed(eager));
    }
    var limited = Realm.builder().budget(50).execution(ExecutionMode.EAGER).build();
    var slow = limited.run(Engine.compile("(function(n){while(n<100){n=n+1;}return n;});"));
    fails("Cancelled", () -> limited.call(slow, 0));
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
      eq(List.of(41d, 42d), log);
      eq(43d, r.call(next));
      fails("TypeError", () -> new Realm().call(next));
    }
    eq(42d, eval("const base={read(){return this.x;}};const o={__proto__:base,x:42};o.read();"));
    eq(7d, eval("const base={x:7};const o={__proto__:base};o.x=8;base.x;"));
    eq(null, eval("const o={x:null};o.x;"));
    eq(Engine.UNDEFINED, eval("const o={};o.y;"));
    eq(3d, eval("const x=3;const a={x};const b={a};b.a.x;"));
    eq(false, eval("({})===({});"));
    fails("SyntaxError", () -> eval("({__proto__:null,__proto__:null});"));
    eq(
        9d,
        eval(
            """
            const base={set x(n){this.n=n;return 100;},get x(){return this.n;}};
            const o={__proto__:base};
            const assigned=o.x=4;
            o.x+assigned+1;
            """));
    eq(3d, eval("const p={set x(v){this.n=v;}};const o={__proto__:p,x:3};o.x;"));
    fails("SyntaxError", () -> eval("({get x(a){}});"));
    var nested = new Realm();
    nested.function("reenter", (context, a) -> nested.call(a.get(0)));
    eq(
        42d,
        nested.run(
            Engine.compile("const o={get x(){return reenter(function(){return 42;});}};o.x;")));
    eq(Engine.UNDEFINED, eval("x; if(false){var x=2;}"));
    eq(3d, eval("var x=1,y=2;var x;x+y;"));
    eq(5d, eval("function f(x){var x;{var y=2;}return x+y;}f(3);"));
    eq(7d, eval("let x=3,y=4; x+y;"));
    fails("SyntaxError", () -> eval("let x;{var x;}"));
    eq(4d, eval("[1,,3,,].length;"));
    eq(Engine.UNDEFINED, eval("[,][0];"));
    eq(8d, eval("const a=[];a[7]=2;a.length;"));
    eq(Engine.UNDEFINED, eval("const a=[1,2];a.length=1;a[1];"));
    eq(0d, eval("const a=[];a['01']=2;a.length;"));
    eq(12d, eval("const o={n:12, f(){return this.n;}};o['f']();"));
    eq("b", eval("'abc'[1];"));
    fails("RangeError", () -> eval("const a=[];a.length=-1;"));
    eq("xyxa", eval("'a'.padStart(4,'xy');"));
    eq("a  ", eval("'a'.padEnd(3);"));
    eq("abc", eval("'abc'.padStart(1,Symbol());"));
    fails("TypeError", () -> eval("'abc'.padEnd(10,Symbol());"));
    eq(false, eval("Symbol('a')===Symbol('a');"));
    eq(42d, eval("const o={}, s=Symbol();o[s]=42;o[s];"));
    eq(Engine.UNDEFINED, eval("const o={};o[Symbol()]=1;o[Symbol()];"));
    eq(6d, eval("function f(x){{let x=3;{{x=x+1;}}}return x;} f(6);"));
    eq(
        3d,
        eval(
            "let i=0;const a=[];while(i<3){let j=i;a[i]=function(){return"
                + " j;};i=i+1;}a[0]()+a[1]()+a[2]();"));
    eq(8d, eval("function f(){try{return 7;}finally{return 8;}}f();"));
    eq(42d, eval("let n=0;function f(){try{return 40;}finally{n=2;}} f()+n;"));
    eq(43d, eval("function f(){try{throw 42;}finally{1;}}try{f();}catch(x){x+1;}"));
    eq("ReferenceError", eval("try{missing;}catch(e){e.name;}"));
    eq(null, eval("try{throw null;}catch(e){e;}"));
    eq(4d, eval("try{try{throw 1;}catch(e){throw e+1;}finally{throw 4;}}catch(e){e;}"));
    eq(6d, eval("function f(){try{try{return 6;}finally{1;}}finally{2;}}f();"));
    fails(
        "Cancelled",
        () ->
            Realm.builder()
                .budget(60)
                .build()
                .run(Engine.compile("try{while(true){}}catch(e){1;}")));
    fails("SyntaxError", () -> eval("throw\n1;"));
    eq("undefined", eval("typeof absent;"));
    eq("object", eval("typeof null;"));
    eq("symbol", eval("typeof Symbol();"));
    fails("ReferenceError", () -> eval("typeof x;let x;"));
    fails("ReferenceError", () -> eval("typeof absent.x;"));
    eq(1d, eval("let i=0;void (i=1);i;"));
    eq(7d, eval("0||1&&7;"));
    eq(0d, eval("0&&missing();"));
    eq(3d, eval("true?false?2:3:missing();"));
    eq(
        42d,
        eval(
            "function C(n){this.n=n;return 0;} C.prototype.get=function(){return this.n;};new"
                + " C(42).get();"));
    eq(true, eval("function C(){}const c=new C; c instanceof C && c.constructor===C;"));
    eq(false, eval("function C(){return {};}new C() instanceof C;"));
    eq(false, eval("function C(){}const c=new C;C.prototype={};c instanceof C;"));
    fails("TypeError", () -> eval("({}) instanceof 1;"));
    fails("TypeError", () -> eval("'use strict';function f(){}f.caller;"));
    fails("TypeError", () -> eval("function f(){}f.arguments=42;"));
    eq(42d, eval("const o={caller:42};o.caller;"));
    fails(
        "TypeError",
        () -> strict("function f(){return f.caller;}function g(){return f();}g()===g;"));
    fails(
        "TypeError",
        () -> strict("function f(){return f.caller;}function g(){'use strict';return f();}g();"));
    eq(true, eval("function f(){return f.caller;}function g(){return f();}g()===g;"));
    eq(null, eval("function f(){return f.caller;}f();"));
    eq(45d, eval("let total=0;for(var i=0;i<10;i++){total+=i;}total;"));
    eq(3d, eval("let n=0;switch(1){case 1:n+=1;case missing():n+=2;break;default:n=9;}n;"));
    eq(4d, eval("let n=0;switch(5){case 1:n=1;break;default:n=4;break;case 2:n=2;}n;"));
    eq(1d, eval("let n=0;a:{switch(1){case 1:n=1;break a;}n=2;}n;"));
    eq(3d, eval("let n=0;switch(1){case 1:n=3;break\ncase 2:n=4}n;"));
    eq(5d, eval("let n=0;switch(1){case 1:n=5;break\ndefault:n=6}n;"));
    eq(2d, eval("let n=0;for(const x of [1,2]){switch(x){case 1:continue\ncase 2:n+=x}}n;"));
    eq(7d, eval("function f(){switch(1){case 1:return 7\ncase 2:return 8}}f();"));
    fails("SyntaxError", () -> Engine.compile("switch(1){case 1:break 2;}"));
    eq(1d, eval("let i='1';i++;"));
    var owner = new Realm();
    var identity = owner.run(Engine.compile("(function(x){return x;});"));
    Object[] supplied = {123};
    eq(123d, owner.call(identity, supplied));
    eq(123, supplied[0]);
    for (int n : new int[] {-1, 0, 1, 255, 256, Integer.MAX_VALUE})
      eq((double) n, owner.call(identity, n));
    eq(-0d, owner.call(identity, -0d));
    eq(Engine.UNDEFINED, owner.call(identity));
    try {
      owner.call(identity, 1, eval("({});"));
      throw new AssertionError("Foreign argument accepted");
    } catch (IllegalArgumentException expected) {
    }
    eq("a😀", eval("'\\x61\\u{1F600}'"));
    eq("A", eval("'\\u0041'"));
    fails("SyntaxError", () -> eval("'\\u{}'"));
    eq(42d, eval("const a=0x20\nconst b=0b1010\na+b"));
    eq(Engine.UNDEFINED, eval("function f(){return /*\\n*/ 1;}f();".replace("\\n", "\n")));
    eq(3d, eval("1\n+2"));
    eq("😀", eval("String.fromCodePoint(0x1F600);"));
    eq(128512d, eval("'😀'.codePointAt(0);"));
    eq(55357d, eval("'😀'.charCodeAt(0);"));
    eq("a", eval("String.fromCharCode(65536+97);"));
    eq("bc", eval("'abcd'.slice(1,-1);"));
    eq("c", eval("'abc'.at(-1);"));
    fails("RangeError", () -> eval("String.fromCodePoint(0x110000);"));
    eq(
        42d,
        eval(
            """
            function* f(){try{yield 1;}finally{yield 2;}}
            const it=f();
            const first=it.next(),cleanup=it.return(39),last=it.next();
            first.value+cleanup.value+last.value;
            """));
    eq(
        13d,
        eval(
            "function* f(){const x=yield 1;return x+1;}const it=f();it.next();it.next(12).value;"));
    eq(
        3d,
        eval(
            "function* f(){try{yield 1;}catch(x){return x;}} const"
                + " it=f();it.next();it.throw(3).value;"));
    eq(true, eval("function* f(){yield 2;}const it=f();it.return(42);it.next().done;"));
    fails("TypeError", () -> eval("function* f(){it.next();} const it=f();it.next();"));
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
    eq(List.of(1d, 2d), events);
    eq(true, eval("const p=Promise.resolve(4);Promise.try(()=>p)===p;"));
    eq(true, eval("class P extends Promise {} P.resolve().then() instanceof P;"));
    var reactions = new Realm();
    reactions.run(
        Engine.compile(
            "let seen=false;Promise.allSettled(false).catch(e=>{seen=Object.getPrototypeOf(e)===TypeError.prototype});"));
    reactions.drainJobs();
    eq(true, reactions.run(Engine.compile("seen;")));
    jobs.drainJobs();
    eq(List.of(1d, 2d, 3d, 4d, 5d, 6d), events);
    eq(1d, strict("function f(a){arguments[0]=3;return a;}f(1);"));
    eq(1d, strict("function f(a){a=2;return arguments[0];}f(1);"));
    eq(1d, eval("function f(a){'use strict';a=2;return arguments[0];}f(1);"));
    eq(2d, eval("function f(){return arguments.length;}f(1,2);"));
    eq(Engine.UNDEFINED, strict("function f(){return this;}f();"));
    eq(true, eval("function f(){return this;}f()===globalThis;"));
    eq(Engine.UNDEFINED, eval("function f(){'use strict';return this;}f();"));
    eq(4d, eval("var x=2;globalThis.x=4;x;"));
    eq(Engine.UNDEFINED, eval("let x=3;globalThis.x;"));
    fails("TypeError", () -> strict("this.undefined=42;this.undefined;"));
    eq(Engine.UNDEFINED, eval("this.undefined=42;this.undefined;"));
    fails("TypeError", () -> eval("'use strict';this.Infinity=42;"));
    var graph =
        Map.of(
            "a", "import {bump} from 'b';export let n=41;bump();export function inc(){n=n+1;}",
            "b", "import {inc} from 'a';export function bump(){inc();}");
    eq(42d, new Realm().runModule("a", graph::get).get("n"));
    eq(
        42d,
        new Realm()
            .runModule(
                "a", id -> "import * as ns from 'a';export let x=41;x++;export const y=ns.x;")
            .get("y"));
    fails(
        "ReferenceError",
        () -> new Realm().runModule("a", id -> "import * as ns from 'a';ns.x;export let x=1;"));
    var graph2 = Map.of("a", "import {x as y} from 'b'; y=3;", "b", "export let x=1;");
    fails("TypeError", () -> new Realm().runModule("a", graph2::get));
    fails(
        "ResolutionError", () -> new Realm().runModule("a", Map.of("a", "import 'missing';")::get));
    eq("2,,6", eval("[1,,3].map(function(x){return x*2;}).join();"));
    eq(false, eval("0 in new Array(3).slice();"));
    eq(true, eval("[,].includes(undefined);"));
    eq(-1d, eval("[,].indexOf(undefined);"));
    eq(6d, eval("[1,2,3].reduce(function(a,b){return a+b;});"));
    // reduce gives what its callback returns, not a typed array.
    eq(true, eval("Array.isArray(new Int8Array([1,2]).reduce((a,b)=>a.concat(b),[]));"));
    // A deleted function length leaves no implicit attributes for a later property.
    eq(
        "true,true,13",
        eval(
            "const g=function(a){};delete g.length;delete Function.prototype.length;g.length=13;"
                + "const d=Object.getOwnPropertyDescriptor(g,'length');"
                + "[d.writable,d.enumerable,d.value].join();"));
    eq(3d, eval("const a=[1];a.push(2,3);a.pop();"));
    eq(2d, eval("[1].map(function(x){return x+this.n;},{n:1})[0];"));
    fails(
        "Cancelled",
        () ->
            Realm.builder().budget(100).build().run(Engine.compile("new Array(1000).indexOf(0);")));
    eq(
        0d,
        eval(
            "let calls=0;const"
                + " a=[1];a.constructor=null;try{a.map(function(){calls++;});}catch(e){}calls;"));
    eq(1d, eval("const a=[1];a.constructor=undefined;a.slice()[0];"));
    eq(6d, eval("[1,2,3].reduce((a,b)=>a+b);"));
    eq(42d, eval("const o={n:40,f(){return ()=>this.n+arguments[0];}};const fn=o.f(2);fn();"));
    eq(5d, eval("const fn=a=>b=>{return a+b;};fn(2)(3);"));
    fails("TypeError", () -> eval("const f=()=>1;new f();"));
    jobs.run(Engine.compile("const next=async x=>await x+1;next(6).then(note);"));
    jobs.drainJobs();
    eq(7d, events.getLast());
    eq(-0d, eval("Math.round(-0.5);"));
    eq(-0d, eval("Math.min(0,-0);"));
    eq(-2d, eval("Math.imul(0xFFFFFFFF,2);"));
    eq(32d, eval("Math.clz32(4294967296);"));
    fails("ReferenceError", () -> eval("async\np => {};"));
    eq(3d, eval("let f=x /* comment */ => x+1; f(2);"));
    eq(1d, eval("Math.sumPrecise([1e30,1,-1e30]);"));
    eq(-0d, eval("Math.sumPrecise([-0]);"));
    eq(0d, eval("Math.acosh(1);"));
    eq(true, eval("new Map().keys().next===new Map().values().next;"));
    eq(false, eval("class S extends Set {} new S().union(new Set()) instanceof S;"));
    eq(5d, eval("Math.hypot(3,4);"));
    eq(1d, eval("Math.f16round(1.00048828125);"));
    eq(false, eval("Number.isFinite('1');"));
    eq(true, eval("Number.isNaN(Number('13f'));"));
    eq(16d, eval("Number('0x10');"));
    eq(
        "12ab",
        eval(
            "const p={b:2};const o={__proto__:p,a:1,'2':0,'1':1};let s='';for(var k in"
                + " o){s+=k;}s;"));
    eq(3d, eval("let n=0;while(true){let x=n++;if(x<2)continue;break;}n;"));
    eq(2d, eval("const a=[1,2];delete a[1];a.length;"));
    eq(false, eval("const a={x:1};delete a.x;'x' in a;"));
    eq("b", eval("const o={b:1};Object.defineProperty(o,'a',{value:3});Object.keys(o).join();"));
    fails(
        "TypeError", () -> strict("const o={};Object.defineProperty(o,'x',{value:3});o.x=4;o.x;"));
    fails(
        "TypeError", () -> strict("const o={};Object.defineProperty(o,'x',{value:3});delete o.x;"));
    eq(3d, eval("const o={};Object.defineProperty(o,'x',{value:3});o.x=4;delete o.x;o.x;"));
    eq(
        "bound f:1",
        eval("function f(a,b){}const bound=f.bind(null,0);bound.name+':'+bound.length;"));
    eq(true, eval("function C(){}const b=C.bind(null);new b instanceof b;"));
    eq(
        true,
        eval(
            "class Base{} let C=Base;for(let i=0;i<100;i++) C=class extends"
                + " C{constructor(){super()}};new C instanceof Base;"));
    fails(
        "TypeError",
        () ->
            eval(
                "let obj=Object.defineProperty({},'p',{value:1});Reflect.defineProperty(new"
                    + " Proxy(obj,{defineProperty(){return true}}),'p',{value:2});"));
    eq(42d, eval("function f(a){return this.n+a;} f.bind({n:40})(2);"));
    eq(42d, eval("const o={valueOf(){return 41;}};o+1;"));
    eq("yes", eval("String({toString(){return 'yes';}});"));
    fails("TypeError", () -> eval("String(Object.create(null));"));
    fails("TypeError", () -> eval("Promise.resolve.call(1,0);"));
    fails(
        "TypeError",
        () -> eval("function C(){Object.preventExtensions(this);}Array.of.call(C,1);"));
    eq(
        0d,
        eval(
            "let count=0;const n={valueOf(){count++;return"
                + " 0;}};[].includes(1,n);[].indexOf(1,n);count;"));
    eq(42d, eval("function f(x){eval('var y=2;x=x+y');return x;}f(40);"));
    eq(3d, eval("function f(x){return eval('arguments[0]');}f(3);"));
    eq("undefined", eval("function f(){'use strict';eval('var x=1');return typeof x;}f();"));
    eq(2d, eval("const x=2;function f(){const x=4;const indirect=eval;return indirect('x');}f();"));
    fails("SyntaxError", () -> strict("function f(eval){return eval(3);} f(x=>x+1);"));
    eq(4d, eval("function f(eval){return eval(3);} f(x=>x+1);"));
    eq(
        "undefined",
        strict("Object.preventExtensions(this);eval('var newGlobal');typeof newGlobal;"));
    fails("TypeError", () -> eval("Object.preventExtensions(this);eval('var newGlobal');"));
    eq("undefined", strict("function f(){eval('var x=1');return typeof x;}f();"));
    fails("SyntaxError", () -> strict("with({}){}"));
    fails("SyntaxError", () -> strict("delete x;"));
    eq(true, eval("delete x;"));
    fails("SyntaxError", () -> strict("function f(a,a){}"));
    eq(2d, eval("function f(a,a){return a;}f(1,2);"));
    fails("SyntaxError", () -> strict("Function('with({}){}');"));
    eq(4294967295d, eval("let n=-1;n>>>=32;n;"));
    eq(16d, eval("2<<1+2;"));
    eq(-1d, eval("~NaN;"));
    fails("SyntaxError", () -> strict("var eval=x=>x+1;eval(3);"));
    fails("ReferenceError", () -> eval("eval('missing <<= 1');"));
    eq(false, eval("Object.keys(globalThis).includes('eval');"));
    eq(
        42d,
        eval(
            "class C{constructor(n){this.x=n;}get value(){return this.x;}static of(n){return new"
                + " C(n);}} C.of(42).value;"));
    eq(true, eval("const C=class Inner{self(){return Inner;}};new C().self()===C;"));
    eq(Engine.UNDEFINED, eval("class C{f(){return this;}}const f=C.prototype.f;f();"));
    fails("TypeError", () -> eval("class C{} C();"));
    fails("ReferenceError", () -> eval("eval('typeof C; class C {}');"));
    fails("SyntaxError", () -> eval("class C{constructor(){} constructor(){}}"));
    eq(5d, eval("function f(a){let x=a;a=2;return a+x;}f(3);"));
    eq(null, eval("function f(){let x=null;return x;}f();"));
    fails("ReferenceError", () -> eval("function f(){return x;let x=2;}f();"));
    fails("ReferenceError", () -> eval("function f(){x=1;let x;}f();"));
    fails("TypeError", () -> eval("function f(){const x=1;x=2;}f();"));
    eq(true, eval("null==undefined && null!=0 && true=='1' && false=='';"));
    eq(true, eval("const x={valueOf(){return 42;}};x==42&&42==x&&x!='41';"));
    eq(0d, eval("let hits=0;const x={valueOf(){hits++;}};x==null;x=={};hits;"));
    eq(true, eval("NaN!=NaN&&0==-0&&'01'!='1'&&Symbol()!=false;"));
    eq(-0d, eval("-0+-0;"));
    eq(0d, eval("1+-1;"));
    eq(255d, eval("254+1;"));
    eq(256d, eval("255+1;"));
    eq(0.25d, eval("0.125+0.125;"));
    eq(Double.NaN, eval("Infinity+-Infinity;"));
    eq(true, eval("9007199254740993n>9007199254740992 && 9007199254740993n!='9007199254740992';"));
    eq(true, eval("BigInt('0xff')===255n&&BigInt.asIntN(8,255n)===-1n;"));
    eq(true, eval("!0n && 1n==true && 0n!=null;"));
    eq("10000000000000000", eval("(1n<<64n).toString(16);"));
    eq(true, eval("-7n/3n===-2n&&-7n%3n===-1n;"));
    fails("TypeError", () -> eval("1n+1;"));
    fails("RangeError", () -> eval("1n/0n;"));
    fails("RangeError", () -> eval("1n<<99999999999n;"));
    eq(512d, eval("2**3**2;"));
    eq(0.25d, eval("2**-2;"));
    fails("SyntaxError", () -> eval("-2**2;"));
    eq(true, eval("let n=2n;n**=10n;n===1024n;"));
    fails("RangeError", () -> eval("2n**(-1n);"));
    eq(true, eval("let n=1n; n++===1n && ++n===3n;"));
    eq(5d, eval("const o={x:2};o.x++ + o.x;"));
    eq(1d, eval("let hits=0;const o={x:1};o[(hits=hits+1)]++;hits;"));
    eq(
        8d,
        eval(
            "function f(n){let i=0;while(i<n){i++;if(i<3)continue;if(i===8)break;}return"
                + " i;}f(12);"));
    eq(4d, eval("function f(n){while(n<4){n++;}if(n>4)return 0;return n;}f(2);"));
    eq(Engine.UNDEFINED, eval("function f(n){if(n){n+1;}} f(true);"));
    eq(0d, eval("null??undefined??0??missing();"));
    eq(1d, eval("const x=1;x||=missing();"));
    eq(4d, eval("function f(x){x??=4;return x;}f(null);"));
    eq(3d, eval("let n=2;n&&=n+1;n;"));
    eq(
        12d,
        eval(
            "let hits=0;const o={get x(){hits++;return null;},set x(v){hits+=v;}};o.x??=11;hits;"));
    eq(4d, eval("const a=[2];let i=0;a[i++]**=2;a[0];"));
    fails("SyntaxError", () -> eval("1??2&&3;"));
    fails("SyntaxError", () -> eval("1||2??3;"));
    eq(0d, eval("let n=0;null?.[n++].x(n++);n;"));
    eq(42d, eval("const o={x:42,f(){return this.x;}};o?.f?.();"));
    eq(true, eval("delete null?.x;"));
    eq(Engine.UNDEFINED, eval("function f(a){return a?.b.c;} f(null);"));
    fails("TypeError", () -> eval("(null?.a).b;"));
    fails("SyntaxError", () -> eval("const o={};o?.x=2;"));
    fails("SyntaxError", () -> eval("const o={};++o?.x;"));
    eq(0.5d, eval("true?.5:0;"));
    eq(10d, eval("let n=0; while(n<10){ n=n+1; } n;"));
    eq(7d, eval("let x=7; {let x=3;} x;"));
    eq(3d, eval("{1+2;}"));
    eq(Engine.UNDEFINED, eval("function f(){ 42; } f();"));
    eq(720d, eval("f(6); function f(n){ if(n<2)return 1; return n*f(n-1); }"));
    eq(0d, eval("function f(n){if(n===0)return n; return f(n-1);} f(2000);"));
    eq("ok3", eval("'ok'+(1+2);"));
    eq(false, eval("NaN===NaN;"));
    eq(true, eval("-0===0;"));
    fails("SyntaxError", () -> eval("const x;"));
    fails("SyntaxError", () -> eval("let y; let y;"));
    fails("SyntaxError", () -> eval("return 3;"));
    fails("ReferenceError", () -> eval("let x=x;"));
    fails("TypeError", () -> eval("const x=1;x=2;"));
    var r = Realm.builder().budget(100).build();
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
        "Cancelled", () -> Realm.builder().budget(50).build().run(Engine.compile("while(true){}")));
    var orders = new Realm();
    List<Object> ids = new ArrayList<>();
    orders.function(
        "price",
        (context, a) -> {
          ids.add(a.get(0));
          return price((double) a.get(0));
        });
    var fn = orders.run(Engine.compile(Files.readString(Path.of("examples/order.js"))));
    eq(25d, orders.call(fn, 0, 1));
    eq(90d, orders.call(fn, 0, 4));
    eq(108d, orders.call(fn, 1, 3));
    fails("Error", () -> orders.call(fn, 2, 1));
    eq(List.of(0d, 0d, 1d, 2d), ids);
    System.out.println("Engine checks passed");
  }

  // A pattern that can only match at the input start, at a line start or at one character is not
  // tried anywhere else, so a search of a long input costs steps for the places it can match.
  // A search everywhere would take a step per position and run out of this budget.
  private static void anchoredSearches() {
    var realm = Realm.builder().budget(100_000).build();
    String text = "c".repeat(1 << 20);
    realm.function("big", (context, args) -> text);
    eq(
        "null|null|null|null|ab:2|xa:1048576|ab:0|null|null|ab:3|aab",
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
                """)));
    // The plain java.util.regex path has no step per position to count, so time it: a search
    // everywhere takes about a millisecond here, the anchored one almost nothing.
    var plain = new Realm();
    plain.function("big", (context, args) -> text);
    long start = System.nanoTime();
    eq(
        false,
        plain.run(
            Engine.compile(
                "const s = big(); let hit = false; for (let i = 0; i < 2000; i++) hit ||="
                    + " /^ab/.test(s); hit;")));
    eq(true, System.nanoTime() - start < 1_000_000_000L);
  }

  // A repeated group recurses once per repetition in both matchers. On a small thread stack the
  // match moves to a thread with a large one instead of failing, whatever the platform default.
  private static void deepMatches() {
    var outcome = new Object[1];
    Thread small =
        new Thread(
            null,
            () -> {
              var realm = Realm.builder().budget(50_000_000).build();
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
    eq("true,cd,false", outcome[0]);
  }

  private static void systemTimeZones() {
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
        eq(zone.getValue(), eval("new Intl.DateTimeFormat().resolvedOptions().timeZone"));
        eq(zone.getValue(), eval("Temporal.Now.timeZoneId()"));
        eq(zone.getValue(), eval("Temporal.Now.zonedDateTimeISO().timeZoneId"));
      }
      eq(
          "Etc/UTC",
          eval("new Intl.DateTimeFormat('en',{timeZone:'Etc/UTC'}).resolvedOptions().timeZone"));
      eq("US/Pacific", eval("Temporal.Now.zonedDateTimeISO('US/Pacific').timeZoneId"));
    } finally {
      TimeZone.setDefault(saved);
    }
  }

  static void sharedCodeChecks() throws Exception {
    // One shared body links to distinct typed hosts, boxed hosts and guest functions.
    var script = Engine.compile("(function(x){return price(x)*2;});");
    for (int round = 0; round < 3; round++) {
      var typed = Realm.builder().budget(10000).execution(ExecutionMode.EAGER).build();
      var boxed = Realm.builder().budget(10000).execution(ExecutionMode.EAGER).build();
      var guest = Realm.builder().budget(10000).execution(ExecutionMode.EAGER).build();
      typed.numericFunction("price", n -> n + 2);
      boxed.function("price", (context, args) -> "7");
      guest.run(Engine.compile("function price(x){return x*3;}"));
      var a = typed.run(script);
      var b = boxed.run(script);
      var c = guest.run(script);
      eq(10d, typed.call(a, 3));
      eq(14d, boxed.call(b, 3));
      eq(18d, guest.call(c, 3));
      eq(0L, framed(guest));
      guest.run(Engine.compile("price=function(x,y){return y===undefined?5:9;};"));
      eq(10d, guest.call(c, 3));
      eq(10d, guest.call(guest.run(script), 3));
      eq(12d, typed.call(a, 4));
      eq(14d, boxed.call(b, 4));
      fails(
          "ReferenceError",
          () -> {
            var empty = Realm.builder().budget(10000).execution(ExecutionMode.EAGER).build();
            empty.call(empty.run(script), 1);
          });
    }
    var source =
        Engine.compile(
            "function price(x){return x*3;} function bill(x){return price(x)*2;} bill(4);");
    try (var workers = java.util.concurrent.Executors.newFixedThreadPool(4)) {
      var results = new ArrayList<java.util.concurrent.Future<Object>>();
      for (int i = 0; i < 24; i++) results.add(workers.submit(() -> new Realm().run(source)));
      for (var result : results) eq(24d, result.get());
    }
    var realm = Realm.builder().budget(10000).execution(ExecutionMode.EAGER).build();
    for (int i = 0; i < 300; i++) {
      var fn = realm.run(Engine.compile("(function(x){return x+" + i + ";});"));
      eq(i + 7d, realm.call(fn, 7));
    }
    eq(0L, framed(realm));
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
    eq(0, process.waitFor());
  }

  static void fileChecks() throws Exception {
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
      eq(20d, new Realm().runtime.scripts.run(file));
      typeStripping();
    } finally {
      if (previous == null) System.clearProperty("rocksteady.cacheDir");
      else System.setProperty("rocksteady.cacheDir", previous);
      try (var paths = Files.walk(dir)) {
        for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
      }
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
    eq(List.of(108d), printed);
    eq(
        42d,
        r.run(
            Engine.compileTypeScript(
                """
                type Pair<T> = { value: T; extra?: string };
                interface Box extends Pair<number> { nested?: Array<Array<number>> }
                function id<T>(v: T): T { return v; }
                const f = (n: number, extra?: string): number => n+1;
                const box = {value: 41} satisfies Box;
                f(id<number>(box!.value as number));
                """)));
    eq(
        "as: number",
        r.run(Engine.compileTypeScript("const mismatch: number='as: number'; mismatch;")));
    eq(1d, r.run(Engine.compileTypeScript("const as = 1; as;")));
    eq(true, r.run(Engine.compileTypeScript("1 < 2 && 5 > 3;")));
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
      eq(List.of(108d, 42d), printed);
      Files.writeString(main, "import('./dep.ts').then(ns=>print(ns.inc(9)));");
      r.runtime.scripts.run(main);
      r.drainJobs();
      eq(List.of(108d, 42d, 10d), printed);
      Files.writeString(main, "export const result=await Promise.resolve(11);print(result);");
      r.runtime.scripts.run(main);
      eq(List.of(108d, 42d, 10d, 11d), printed);
    } finally {
      Files.deleteIfExists(dep);
      Files.deleteIfExists(main);
      Files.delete(dir);
    }
  }

  static void typedCalls() throws Exception {
    var source = Engine.compile(Files.readString(Path.of("examples/order.js")));
    var fast = Realm.builder().budget(1000).execution(ExecutionMode.EAGER).build();
    Object add = fast.run(Engine.compile("(function(a,b){return a+b;});"));
    eq(3d, fast.call(add, 1, 2));
    eq(4d, fast.call(add, 1d, 3));
    eq("x2", fast.call(add, "x", 2));
    eq(3d, fast.call(add, new Object[] {1, 2}));
    eq(Double.NaN, fast.call(add, 1));
    // The string and the missing argument needed frames.
    eq(2L, framed(fast));
    fails("TypeError", () -> new Realm().call(add, 1, 2));
    var dynamic = Realm.builder().budget(1000).execution(ExecutionMode.EAGER).build();
    Object[] replies = {"25", 40d, java.math.BigInteger.ONE, null};
    int[] index = {0};
    dynamic.function("price", (context, a) -> replies[index[0]++]);
    var priced = dynamic.run(source);
    eq(90d, dynamic.call(priced, 0, 4));
    eq(108d, dynamic.call(priced, 1, 3));
    fails("TypeError", () -> dynamic.call(priced, 1, 3));
    eq(0d, dynamic.call(priced, 1, 3));
    // Only the first reply, a string, failed a type guard and finished in a frame.
    eq(1L, framed(dynamic));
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
    eq(108d, order.applyAsDouble(1, 3));
    eq(90d, realm.call(fn, 0, 4));
    eq(0L, framed(realm));
    eq(25d, realm.call(fn, "0", 1));
    fails("Error", () -> order.applyAsDouble(2, 3));
    eq(4, calls[0]);
    var other = new Realm();
    fails("TypeError", () -> other.bindBinary(fn));
    other.numericFunction("price", x -> 1d);
    eq(3d, other.bindBinary(other.run(source)).applyAsDouble(1, 3));
    var captured = realm.run(Engine.compile("(function(k){return function(n){return k+n;};})(3);"));
    eq(5d, realm.bindUnary(captured).applyAsDouble(2));
    var strict = Realm.builder().budget(4).build();
    int[] effects = {0};
    strict.numericFunction(
        "hit",
        x -> {
          effects[0]++;
          return x;
        });
    var call = strict.bindUnary(strict.run(Engine.compile("(function(x){return hit(x)+1;});")));
    fails("Cancelled", () -> call.applyAsDouble(1));
    eq(1, effects[0]);
    fails("Cancelled", () -> call.applyAsDouble(1));
    var recursive = Realm.builder().budget(80).build();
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
    eq(7, count);
    Map<String, Object> harnessNegative =
        Map.of("negative", Map.of("phase", "runtime", "type", "Test262Error"));
    eq("harness-pass", Suite.run("throw new Test262Error();", harnessNegative, List.of()));
    eq("fail", Suite.run("throw {name:'Test262Error'};", harnessNegative, List.of()));
    var diagnostic = new Realm();
    eq(
        true,
        diagnostic.run(
            Engine.compile(
                """
                Function("return this")() === globalThis &&
                new Function("return this")() === globalThis &&
                Function("return this").call(null) === globalThis &&
                Function("return this").call(2).valueOf() === 2 &&
                Function("'use strict';return this")() === undefined;
                """)));
    eq(2d, diagnostic.run(Engine.compile("Function('a','a','return a')(1,2);")));
    eq(true, diagnostic.run(Engine.compile("Function('return this===this').call(2);")));
    fails(
        "SyntaxError",
        () -> diagnostic.run(Engine.compile("Function('a','a','\"use strict\";return a');")));
    eq(3d, diagnostic.run(Engine.compile("Function('o','with(o){x++;return x;}')({x:2});")));
    fails(
        "SyntaxError",
        () -> diagnostic.run(Engine.compile("Function(\"'use strict';with({}){}\");")));
    fails(
        "SyntaxError",
        () -> diagnostic.run(Engine.compile("Function(\"function eval(){'use strict';}\");")));
    var forced = Realm.builder().forceStrict().build();
    fails("SyntaxError", () -> forced.run(Engine.compile("Function('with({}){}');")));
    fails("RangeError", () -> diagnostic.run(Engine.compile("new ArrayBuffer(256*1024*1024+1);")));
    eq(134217728d, diagnostic.run(Engine.compile("new ArrayBuffer(128*1024*1024).byteLength;")));
    fails("SyntaxError", () -> forced.run(Engine.compile("Function('a','a','return a');")));
    eq(true, forced.run(Engine.compile("Function('return this')() === undefined;")));
    eq(
        "harness-pass",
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
            List.of()));
    var includes = Map.<String, Object>of("includes", List.of("fnGlobalObject.js"));
    eq(
        "harness-pass",
        Suite.run(
            "assert.sameValue(fnGlobalObject(),globalThis);"
                + "assert.sameValue(Function('\"use strict\";return this;')(),undefined);",
            includes,
            List.of()));
    eq(
        "harness-pass",
        Suite.run(
            "let r=$262.createRealm();assert.notSameValue(r.global.TypeError,TypeError);assert.sameValue(r.evalScript('1+2'),3);let"
                + " other=r.global.Function('throw new"
                + " TypeError()');assert.throws(r.global.TypeError,other);",
            Map.of(),
            List.of()));
    eq(
        "limit",
        Suite.run(
            "let child=$262.createRealm();child.evalScript('for(;;){}');", Map.of(), List.of()));
    var parseNegative =
        Map.<String, Object>of("negative", Map.of("phase", "parse", "type", "SyntaxError"));
    var resolutionNegative =
        Map.<String, Object>of("negative", Map.of("phase", "resolution", "type", "SyntaxError"));
    eq(
        "harness-pass",
        Suite.run("import {missing} from './entry.js';", resolutionNegative, List.of("module")));
    eq(
        "runtime-error",
        Suite.run("throw new SyntaxError();", resolutionNegative, List.of("module")));
    var runtimeNegative =
        Map.<String, Object>of("negative", Map.of("phase", "runtime", "type", "ReferenceError"));
    eq("harness-pass", Suite.run("function f(...x,y){}", parseNegative, List.of()));
    eq("unverified-negative", Suite.run("function f(", parseNegative, List.of()));
    eq("fail", Suite.run("throw new SyntaxError();", parseNegative, List.of()));
    eq("compile-error", Suite.run("function f(...x,y){}", runtimeNegative, List.of()));
    eq("harness-pass", Suite.run("x;let x;", runtimeNegative, List.of()));
    eq("unverified-negative", Suite.run("unavailableHost;", runtimeNegative, List.of()));
    String reviewed =
        Files.readString(Suite.root.resolve("language/statements/switch/scope-lex-class.js"));
    eq("harness-pass", Suite.run(reviewed, runtimeNegative, List.of()));
    eq("unverified-negative", Suite.run(reviewed + "\n", runtimeNegative, List.of()));
    eq(
        "harness-pass",
        Suite.run(
            "let x=Promise.withResolvers();Promise.all([x.promise,{then(ok,fail){ok(4);fail(0);}}]).finally(()=>{}).then(a=>assert.compareArray(a,[3,4])).then($DONE,$DONE);x.resolve(3);",
            Map.of(),
            List.of("async")));
    eq(
        "harness-pass",
        Suite.run(
            "Promise.any([Promise.reject(2)]).catch(e=>assert.sameValue(e.errors[0],2)).then($DONE,$DONE);",
            Map.of(),
            List.of("async")));
    eq(
        "harness-pass",
        Suite.run(
            "class C{static async *f([x=4]=[]){yield x;}}"
                + " C.f().next().then(v=>assert.sameValue(v.value,4)).then($DONE,$DONE);",
            Map.of(),
            List.of("async")));
    eq(
        "harness-pass",
        Suite.run(
            "async function f(){let n=0;for await(let [x] of (async function*(){yield*"
                + " [[42]];})()){n+=x;}assert.sameValue(n,42);} f().then($DONE,$DONE);",
            Map.of(),
            List.of("async")));
    eq(
        "harness-pass",
        Suite.run(
            "async function* gen(){for await(let v of [Promise.resolve(3)])yield await v;return"
                + " 5;}let"
                + " g=gen(),log=[];g.next().then(v=>log.push(v.value));g.next().then(v=>{assert.sameValue(v.done,true);assert.sameValue(v.value,5);assert.sameValue(log[0],3);}).then($DONE,$DONE);",
            Map.of(),
            List.of("async")));
    eq(
        "harness-pass",
        Suite.run(
            "verifyProperty({x:1},'x',{value:1,writable:true,enumerable:true,configurable:true});",
            Map.of("includes", List.of("propertyHelper.js")),
            List.of()));
    eq("harness-pass", Suite.run("Promise.resolve().then($DONE);", Map.of(), List.of("async")));
    eq("async-incomplete", Suite.run("Promise.resolve();", Map.of(), List.of("async")));
    eq("fail", Suite.run("$DONE();$DONE();", Map.of(), List.of("async")));
    eq("fail", Suite.run("$DONE(new Error('failure'));", Map.of(), List.of("async")));
    eq("harness-pass", Suite.run("assert.compareArray([1,NaN],[1,NaN]);", Map.of(), List.of()));
    eq("fail", Suite.run("assert.sameValue(1,2);", Map.of(), List.of()));
    eq("fail", Suite.run("assert.throws(TypeError,function(){missing;});", Map.of(), List.of()));
    eq("fail", Suite.run("assert.throws(TypeError,function(){});", Map.of(), List.of()));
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
      eq((count / 2d) * expected, sum);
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
    var baseline = Realm.builder().budget(1_000_000).execution(ExecutionMode.BASELINE).build();
    baseline.function("price", (context, a) -> price((double) a.get(0)));
    var cold = baseline.run(Engine.compile(source));
    measure("Baseline", "order", 183, i -> (double) baseline.call(cold, i, 3));
    var typed = new Realm();
    typed.numericFunction("price", Checks::price);
    long start = System.nanoTime();
    var pricing = typed.bindBinary(typed.run(Engine.compile(source)));
    System.out.println("bind ns/order " + (System.nanoTime() - start));
    measure("Typed", "order", 183, i -> pricing.applyAsDouble(i, 3));
    eq(0L, framed(typed));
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
        eq(before, framed(typed));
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
    eq(19999L, realm.diagnostics().get("moduleCodeHits"));
    Object order = realm.runModule(id, resolver).get("order");
    measure("Rocksteady", "moduleCall", 183, i -> (double) realm.call(order, i, 3));
    var shared = Realm.builder().modules(resolver).reuseModules().build();
    shared.function("price", (context, args) -> price((double) args.get(0)));
    measure(
        "Instance",
        "moduleLoad",
        183,
        i -> (double) shared.call(shared.runModule(id).get("order"), i, 3));
    eq(0L, shared.diagnostics().get("moduleCodeHits"));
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
