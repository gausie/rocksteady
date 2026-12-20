module ie.gaus.rocksteady.bindings {
  requires java.compiler;

  exports ie.gaus.rocksteady.bindings;

  provides javax.annotation.processing.Processor with
      ie.gaus.rocksteady.bindings.internal.BindingProcessor;
}
