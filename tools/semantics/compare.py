#!/usr/bin/env python3
"""Compare the same strict script and module graph in local JVM, V8 and Firefox processes."""
import argparse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import shutil
import secrets
import subprocess
import tempfile
import threading

here = Path(__file__).resolve().parent
inputs = ("script.js", "counter.mjs", "view.mjs", "entry.mjs")


def canonical(value):
    # JSON types matter, even where Python treats a boolean and integer as equal.
    return json.dumps(value, sort_keys=True, ensure_ascii=False)


html = b"""<!doctype html><meta charset="utf-8"><title>Local runtime check</title>
<script>
function recordResult(text) {
  return fetch("./result", {method:"POST", body:text});
}
addEventListener("error", (e) => recordResult(JSON.stringify({error: String(e.message)})));
addEventListener("unhandledrejection", (e) => recordResult(JSON.stringify({error:String(e.reason)})));
</script>
<script src="./script.js"></script>
<script type="module" src="./entry.mjs"></script>"""


def spider_monkey(browser):
    prefix = "/" + secrets.token_urlsafe(12) + "/"
    files = {prefix + name: (here / name).read_bytes() for name in inputs}
    got = {}
    done = threading.Event()

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_GET(self):
            if self.path != prefix and self.path not in files:
                self.send_error(404)
                return
            content = files.get(self.path, html)
            self.send_response(200)
            self.send_header("Content-Type",
                             "text/html" if self.path == prefix else "text/javascript; charset=utf-8")
            self.send_header("Content-Length", str(len(content)))
            self.end_headers()
            self.wfile.write(content)

        def do_POST(self):
            try:
                size = int(self.headers.get("Content-Length", 0))
                if self.path != prefix + "result" or not 0 < size < 32768:
                    raise ValueError
                data = json.loads(self.rfile.read(size))
                if not isinstance(data, dict) or set(data) not in ({"error"}, {"script"}, {"module"}):
                    raise ValueError
            except ValueError:
                self.send_error(400)
                return
            got.update(data)
            self.send_response(204)
            self.end_headers()
            if "error" in got or ("script" in got and "module" in got):
                done.set()

    prefs = {
        "browser.shell.checkDefaultBrowser": False,
        "browser.startup.page": 0,
        "browser.startup.homepage_override.mstone": "ignore",
        "browser.aboutwelcome.enabled": False,
        "browser.newtabpage.enabled": False,
        "browser.newtabpage.activity-stream.feeds.telemetry": False,
        "datareporting.healthreport.uploadEnabled": False,
        "datareporting.policy.dataSubmissionEnabled": False,
        "network.captive-portal-service.enabled": False,
        "network.connectivity-service.enabled": False,
        "network.proxy.type": 1,
        "network.proxy.http": "127.0.0.1",
        "network.proxy.http_port": 1,
        "network.proxy.ssl": "127.0.0.1",
        "network.proxy.ssl_port": 1,
        "network.proxy.no_proxies_on": "localhost, 127.0.0.1",
    }
    with tempfile.TemporaryDirectory() as tmp, ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        profile = Path(tmp, "browser")
        profile.mkdir()
        (profile / "user.js").write_text("".join(
            f'user_pref("{key}", {json.dumps(value)});\n' for key, value in prefs.items()))
        url = f"http://127.0.0.1:{server.server_port}{prefix}"
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        env = {**os.environ, "MOZ_HEADLESS": "1", "MOZ_CRASHREPORTER_DISABLE": "1",
               "MOZ_NO_REMOTE": "1"}
        browser_run = subprocess.Popen(
            [browser, "--headless", "--no-remote", "--profile", str(profile), url],
            env=env, cwd=tmp, stdout=subprocess.DEVNULL)
        try:
            if not done.wait(45):
                raise RuntimeError(f"Firefox did not finish (exit {browser_run.poll()}) {got}")
            if "error" in got:
                raise RuntimeError("Firefox " + str(got))
        finally:
            server.shutdown()
            thread.join()
            if browser_run.poll() is None:
                browser_run.terminate()
                try:
                    browser_run.wait(10)
                except subprocess.TimeoutExpired:
                    browser_run.kill()
                    browser_run.wait()
    return got


def local(command):
    output = subprocess.check_output(command, cwd=here, timeout=45, text=True)
    result = {}
    for line in output.splitlines():
        data = json.loads(line)
        if not isinstance(data, dict) or result.keys() & data.keys():
            raise RuntimeError(f"Unexpected output from {command[0]} {data}")
        result.update(data)
    return result


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("jar", type=Path)
    p.add_argument("--firefox", default="firefox")
    p.add_argument("--node", default="node")
    p.add_argument("--report", type=Path)
    a = p.parse_args()

    def installed(executable):
        path = shutil.which(executable)
        if not path:
            p.error(f"Missing local executable {executable}")
        return str(Path(path).absolute())

    jar = a.jar.resolve(strict=True)
    jvm = local([installed("java"), "-Drocksteady.cacheDir=", "-cp", str(jar),
                 "Review.java", str(here)])
    node = local([installed(a.node), "--unhandled-rejections=strict", "v8.cjs"])
    browser = spider_monkey(installed(a.firefox))
    result = {"SpiderMonkey": browser, "V8": node, "Rocksteady": jvm}
    if a.report:
        a.report.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n")
    for engine, sections in result.items():
        if set(sections) != {"script", "module"} or not all(
                isinstance(data, dict) and data for data in sections.values()):
            raise SystemExit(f"Incomplete results from {engine}: {sections}")
    for name, wanted in node.items():
        print(name, len(wanted), "observations")
        for key in sorted(set().union(*(data[name] for data in result.values()))):
            values = {engine: data[name].get(key, "<missing>") for engine, data in result.items()}
            if len(set(map(canonical, values.values()))) != 1:
                print(key, values)
    if len(set(map(canonical, result.values()))) != 1:
        raise SystemExit("Observations differ")
    print("All observations agree")


if __name__ == "__main__":
    main()
