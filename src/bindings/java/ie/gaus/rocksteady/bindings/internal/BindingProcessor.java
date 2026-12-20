package ie.gaus.rocksteady.bindings.internal;

import static ie.gaus.rocksteady.bindings.internal.Exports.*;
import static javax.lang.model.element.Modifier.*;

import ie.gaus.rocksteady.bindings.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;
import javax.annotation.processing.*;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.*;
import javax.lang.model.type.*;
import javax.tools.Diagnostic;
import javax.tools.StandardLocation;

/** Builds native registrations from source declarations. No engine classes are loaded by javac. */
@SupportedAnnotationTypes("ie.gaus.rocksteady.bindings.*")
@SupportedSourceVersion(SourceVersion.RELEASE_25)
@SupportedOptions("rocksteady.typescript")
public final class BindingProcessor extends AbstractProcessor {
  private static final String CONTEXT = "ie.gaus.rocksteady.nativeapi.NativeContext";
  private static final Pattern IDENTIFIER = Pattern.compile("[a-zA-Z_$][a-zA-Z_$0-9]*");
  private static final Set<String> RESERVED =
      Set.of(
          ("arguments eval await break case catch class const continue debugger default delete do "
                  + "else enum export extends false finally for function if implements import in instanceof "
                  + "interface let new null package private protected public return static super switch this "
                  + "throw true try typeof var void while with yield")
              .split(" "));

  private static final class Invalid extends RuntimeException {}

  private final Set<String> declarations = new HashSet<>();

  private Invalid error(Element element, String message) {
    processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, message, element);
    return new Invalid();
  }

  @Override
  public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
    if (round.processingOver()) return true;
    var owners = new LinkedHashSet<TypeElement>();
    for (var a : annotations) {
      for (var annotated : round.getElementsAnnotatedWith(a)) {
        var owner = annotated instanceof TypeElement ? annotated : annotated.getEnclosingElement();
        if (owner instanceof TypeElement type) owners.add(type);
      }
    }
    var models = new LinkedHashMap<TypeElement, Exports>();
    for (var owner : owners) {
      try {
        models.put(owner, inspect(owner));
      } catch (Invalid ignored) {
        // The diagnostic identifies the offending declaration. Check other hosts too.
      }
    }
    if (models.size() != owners.size()) return true;
    var option = processingEnv.getOptions().getOrDefault("rocksteady.typescript", "false");
    boolean typescript = option == null || option.equals("true");
    if (!typescript && !option.equals("false")) {
      processingEnv
          .getMessager()
          .printMessage(Diagnostic.Kind.ERROR, "Expected -Arocksteady.typescript=true or false");
      return true;
    }
    for (var model : models.values()) {
      try {
        if (model.module()) checkTypes(model, models);
        if (typescript && model.module()) writeDeclaration(model, models);
        var file = processingEnv.getFiler().createSourceFile(model.binding(), model.host());
        try (var writer = file.openWriter()) {
          writer.write(
              JavaAdapter.generate(
                  model,
                  models,
                  processingEnv.getElementUtils().getConstantExpression(model.name())));
        }
      } catch (Invalid ignored) {
      } catch (IOException e) {
        error(model.host(), "Cannot generate " + model.binding() + " (" + e.getMessage() + ")");
      }
    }
    return true;
  }

  private void writeDeclaration(Exports module, Map<TypeElement, Exports> models)
      throws IOException {
    String id = module.name();
    if (!id.matches("[a-zA-Z0-9_@$][a-zA-Z0-9_@$./:-]*"))
      throw error(module.host(), "Expected a non-relative TypeScript module name");
    if (!declarations.add(id)) throw error(module.host(), "Duplicate TypeScript module " + id);
    for (var type : module.types()) {
      if (TypeScript.restricted(models.get(type).name()))
        throw error(type, "Invalid TypeScript class name " + models.get(type).name());
    }
    String path = "META-INF/rocksteady/types/" + module.binding() + ".d.ts";
    var file =
        processingEnv
            .getFiler()
            .createResource(StandardLocation.CLASS_OUTPUT, "", path, module.host());
    try (var out = file.openOutputStream()) {
      out.write(TypeScript.generate(module, models).getBytes(StandardCharsets.UTF_8));
    }
  }

  private Exports inspect(TypeElement owner) {
    var module = owner.getAnnotation(JsModule.class);
    var type = owner.getAnnotation(JsType.class);
    if ((module == null) == (type == null))
      throw error(owner, "Binding owner must have exactly one of @JsModule or @JsType");
    if (!(owner.getKind().isClass() || owner.getKind() == ElementKind.INTERFACE)
        || !owner.getTypeParameters().isEmpty())
      throw error(owner, "Expected a non-generic class or interface");
    for (Element e = owner; e instanceof TypeElement t; e = t.getEnclosingElement()) {
      if (!t.getModifiers().contains(PUBLIC)
          || t.getNestingKind().isNested() && !t.getModifiers().contains(STATIC))
        throw error(e, "Binding hosts must be public and nested classes must be static");
    }
    String name = name(owner, module != null ? module.value() : type.value());
    var types = module == null ? List.<TypeElement>of() : exportedTypes(owner, module);
    var functions = new ArrayList<Call>();
    var getters = new LinkedHashMap<String, Call>();
    var setters = new LinkedHashMap<String, Call>();
    var instance = new HashMap<String, Set<Integer>>();
    var statics = new HashMap<String, Set<Integer>>();
    Call constructor = null;
    for (var member : owner.getEnclosedElements()) {
      if (!(member instanceof ExecutableElement method)) continue;
      var fn = method.getAnnotation(JsFunction.class);
      var staticFn = method.getAnnotation(JsStaticFunction.class);
      var property = method.getAnnotation(JsProperty.class);
      var ctor = method.getAnnotation(JsConstructor.class);
      int count =
          (fn == null ? 0 : 1)
              + (staticFn == null ? 0 : 1)
              + (property == null ? 0 : 1)
              + (ctor == null ? 0 : 1);
      if (count == 0) continue;
      if (count != 1) throw error(method, "Choose one binding annotation per member");
      if (method.getModifiers().contains(STATIC) != (staticFn != null))
        throw error(
            method,
            "Use @JsStaticFunction only for static methods and @JsFunction for instance methods");
      if (ctor != null) {
        if (module != null || constructor != null || owner.getModifiers().contains(ABSTRACT))
          throw error(method, "Only one @JsConstructor is allowed on a concrete @JsType");
        constructor = call(method, name);
        continue;
      }
      String key =
          name(
              method,
              fn != null ? fn.value() : staticFn != null ? staticFn.value() : property.value());
      validateName(method, key, module != null);
      if (module == null
          && (staticFn == null
              ? key.equals("constructor")
              : Set.of("name", "length", "prototype").contains(key)))
        throw error(method, "Reserved native member " + key);
      var call = call(method, key);
      if (property != null) {
        if (module != null) throw error(method, "@JsProperty requires a @JsType");
        boolean setter = call.result().javaType().equals("void");
        if (call.arity() != (setter ? 1 : 0))
          throw error(method, "Expected a zero-argument getter or one-argument void setter");
        if ((setter ? setters : getters).putIfAbsent(key, call) != null)
          throw error(method, "Duplicate property " + key);
      } else {
        var table = module != null || staticFn == null ? instance : statics;
        if (!table.computeIfAbsent(key, k -> new HashSet<>()).add(call.arity()))
          throw error(method, "Duplicate export " + key + " with arity " + call.arity());
        functions.add(call);
      }
    }
    for (var setter : setters.values()) {
      var get = getters.get(setter.name());
      if (get == null || !get.result().equals(setter.parameters().getFirst().value()))
        throw error(setter.method(), "Missing matching getter for " + setter.name());
    }
    var properties = new ArrayList<Property>();
    for (var get : getters.values()) {
      if (instance.containsKey(get.name()))
        throw error(get.method(), "Duplicate export " + get.name());
      properties.add(new Property(get, setters.get(get.name())));
    }
    if (module == null) validateName(owner, name, true);
    var pkg = processingEnv.getElementUtils().getPackageOf(owner).getQualifiedName().toString();
    var prefix = pkg.isEmpty() ? "" : pkg + ".";
    String binding =
        prefix
            + owner.getQualifiedName().toString().substring(prefix.length()).replace('.', '_')
            + "Bindings";
    return new Exports(
        owner, name, binding, module != null, types, constructor, functions, properties);
  }

  private static String name(Element member, String requested) {
    return requested.isEmpty() ? member.getSimpleName().toString() : requested;
  }

  static boolean identifier(String name) {
    return IDENTIFIER.matcher(name).matches() && !RESERVED.contains(name);
  }

  private void validateName(Element member, String name, boolean binding) {
    if (binding ? !identifier(name) : !IDENTIFIER.matcher(name).matches())
      throw error(member, "Invalid JavaScript export name " + name);
  }

  private List<TypeElement> exportedTypes(TypeElement owner, JsModule module) {
    var result = new ArrayList<TypeElement>();
    for (var e : owner.getEnclosedElements())
      if (e instanceof TypeElement t && t.getAnnotation(JsType.class) != null) result.add(t);
    try {
      module.types();
    } catch (MirroredTypesException e) {
      for (var mirror : e.getTypeMirrors()) {
        if (!(mirror instanceof DeclaredType d)
            || !(d.asElement() instanceof TypeElement t)
            || t.getAnnotation(JsType.class) == null)
          throw error(owner, "Expected @JsType in this compilation for " + mirror);
        result.add(t);
      }
    }
    return result;
  }

  private void checkTypes(Exports module, Map<TypeElement, Exports> models) {
    var names = new HashSet<String>();
    module.functions().forEach(f -> names.add(f.name()));
    var group = new ArrayList<Exports>();
    group.add(module);
    for (var type : module.types()) {
      var model = models.get(type);
      if (model == null) throw error(module.host(), "Missing @JsType " + type);
      if (!names.add(model.name())) throw error(module.host(), "Duplicate export " + model.name());
      group.add(model);
    }
    for (var model : group) {
      var signatures = new ArrayList<>(model.functions());
      if (model.constructor() != null) signatures.add(model.constructor());
      for (var prop : model.properties()) signatures.add(prop.get());
      for (var call : signatures) {
        checkValue(module, call, call.result());
        for (var param : call.parameters()) checkValue(module, call, param.value());
      }
    }
  }

  private void checkValue(Exports module, Call call, Value value) {
    if (value.nativeType() != null && !module.types().contains(value.nativeType()))
      throw error(call.method(), "Export " + value.javaType() + " from @JsModule " + module.name());
  }

  private Call call(ExecutableElement method, String key) {
    if (!method.getModifiers().contains(PUBLIC)
        || !method.getTypeParameters().isEmpty()
        || method.isVarArgs())
      throw error(method, "Expected a public, non-generic, fixed-arity member");
    for (var t : method.getThrownTypes()) {
      if (!subtype(t, "java.lang.Exception") && !subtype(t, "java.lang.Error"))
        throw error(method, "Native callbacks can only throw Exception or Error");
    }
    boolean context = false;
    var parameters = new ArrayList<Parameter>();
    for (var param : method.getParameters()) {
      if (!context && parameters.isEmpty() && param.asType().toString().equals(CONTEXT)) {
        context = true;
        continue;
      }
      parameters.add(new Parameter(param.getSimpleName().toString(), value(param, param.asType())));
    }
    return new Call(method, key, context, parameters, value(method, method.getReturnType()));
  }

  private boolean subtype(TypeMirror type, String name) {
    return processingEnv
        .getTypeUtils()
        .isSubtype(type, processingEnv.getElementUtils().getTypeElement(name).asType());
  }

  private Value value(Element site, TypeMirror type) {
    var text = type.toString();
    if (Set.of("boolean", "int", "double", "java.lang.String", "java.lang.Object", "void")
        .contains(text)) return new Value(text, null);
    if (type instanceof DeclaredType d
        && d.asElement() instanceof TypeElement e
        && e.getAnnotation(JsType.class) != null) return new Value(text, e);
    throw error(site, "Unsupported native binding type " + type);
  }
}
