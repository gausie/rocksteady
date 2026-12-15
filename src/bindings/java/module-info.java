module org.rocksteady.bindings {
  requires java.compiler;

  exports rocksteady.bindings;

  provides javax.annotation.processing.Processor with
      rocksteady.bindings.internal.BindingProcessor;
}
