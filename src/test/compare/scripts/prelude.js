// Loaded before every program. Rocksteady runs every script as strict code, so globals that the
// harnesses assign without declaring are declared here; declaring them changes nothing for the
// other engines. Octane only logs to the console, and zlib's Emscripten shell code expects d8's
// print and read, which it never calls with anything that matters.
var alert;
var console = typeof console == 'undefined' ? { log: function () {} } : console;
var print = typeof print == 'function' ? print : function () {};
var read = typeof read == 'function' ? read : function () { return ''; };

// A fingerprint of a syntax tree: how many nodes it has and the total length of identifier
// names. Iterative, so a deep tree does not depend on an engine's stack depth.
function bench_tree(root) {
  var nodes = 0, names = 0, stack = [root];
  while (stack.length > 0) {
    var value = stack.pop();
    if (value === null || typeof value != 'object') continue;
    if (typeof value.type == 'string') {
      nodes++;
      if (value.type == 'Identifier') names += value.name.length;
    }
    for (var key in value) stack.push(value[key]);
  }
  return nodes + ' nodes, ' + names + ' name chars';
}

function bench_text(text) {
  var hash = 0;
  for (var i = 0; i < text.length; i++) hash = (hash * 31 + text.charCodeAt(i)) | 0;
  return text.length + ' chars, hash ' + hash;
}
