module org.scriptajav.bindings {
  requires java.compiler;

  exports scriptajav.bindings;

  provides javax.annotation.processing.Processor with
      scriptajav.bindings.internal.BindingProcessor;
}
