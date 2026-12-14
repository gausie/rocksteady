package scriptajav.internal.modules;

import scriptajav.internal.compiler.ScriptCompiler.ModuleCode;

record ModuleSource(String id, String source, ModuleCode compiled) {}
