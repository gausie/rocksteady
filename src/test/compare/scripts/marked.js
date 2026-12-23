// marked renders the CommonMark spec, about 10,000 lines of Markdown, to HTML.
var bench_input = readInput();

function bench_setup() {}

function bench_run() {
  return bench_text(marked(bench_input));
}

function bench_teardown() {}
