#!/usr/bin/env python3
"""Run the packaged JAR in an independent JVM against a loopback model server."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

RECORDS = []
LOCK = threading.Lock()


class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def do_POST(self):
        length = int(self.headers.get("Content-Length", "0"))
        body = json.loads(self.rfile.read(length).decode("utf-8"))
        model = body.get("model", "")
        stream = bool(body.get("stream"))
        with LOCK:
            RECORDS.append({"model": model, "stream": stream})
        content = {
            "primary-wire": "普通问答已完成。[[MINION_TASK_COMPLETE]]",
            "title-wire": "离线标题",
            "compaction-wire": "【摘要】本地压缩完成\n【最新用户要求】继续\n【已完成及证据】已验证\n【未完成】无\n【关键决定及原因】无\n【证据位置】无\n【失败尝试】无",
            "review-wire": "{\"status\":\"completed\",\"kind\":\"answer\",\"reason\":\"ok\",\"evidence\":[\"reply\"]}",
        }.get(model, "unknown model")
        if stream:
            payload = ("data: " + json.dumps({"choices": [{"delta": {"content": content}, "finish_reason": "stop"}]},
                                                   ensure_ascii=False) + "\n\n"
                       + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":20,\"completion_tokens\":8}}\n\n"
                       + "data: [DONE]\n\n").encode("utf-8")
            content_type = "text/event-stream"
        else:
            payload = json.dumps({"choices": [{"finish_reason": "stop", "message": {
                "role": "assistant", "content": content}}],
                "usage": {"prompt_tokens": 20, "completion_tokens": 8}}, ensure_ascii=False).encode("utf-8")
            content_type = "application/json"
        self.send_response(200)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--java-home", type=Path, required=True)
    parser.add_argument("--work", type=Path, default=Path("target/p2-jvm-smoke"))
    args = parser.parse_args()
    jar = args.jar.resolve()
    java_home = args.java_home.resolve()
    work = args.work.resolve()
    if work.exists():
        shutil.rmtree(str(work))
    (work / "classes").mkdir(parents=True)
    home, project = work / "home", work / "project"
    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=server.serve_forever)
    thread.daemon = True
    thread.start()
    try:
        separator = ";" if __import__("os").name == "nt" else ":"
        subprocess.run([str(java_home / "bin" / "javac"), "-encoding", "UTF-8", "-cp", str(jar),
                        "-d", str(work / "classes"), str((Path(__file__).parent / "P2JvmSmoke.java").resolve())],
                       check=True, timeout=60)
        result = subprocess.run([str(java_home / "bin" / "java"), "-Dfile.encoding=UTF-8",
                                 "-cp", str(work / "classes") + separator + str(jar),
                                 "P2JvmSmoke", str(home), str(project), str(server.server_port)],
                                check=False, timeout=90, capture_output=True, text=True, encoding="utf-8", errors="replace")
        if result.returncode:
            print(result.stdout.strip())
            print(result.stderr.strip())
            raise RuntimeError("independent JVM exited with status " + str(result.returncode))
        print(result.stdout.strip())
        with LOCK:
            records = list(RECORDS)
        (work / "requests.json").write_text(json.dumps(records, indent=2), encoding="utf-8")
        models = [record["model"] for record in records]
        if len(records) != 4:
            raise AssertionError("expected primary/title/compaction/review = 4 requests, got " + repr(records))
        if models != ["primary-wire", "title-wire", "compaction-wire", "review-wire"]:
            raise AssertionError("wrong request order or routing: " + repr(models))
        # SideQuery.complete uses the client's streaming completion API; stop review is isolated non-streaming.
        if [record["stream"] for record in records] != [True, True, True, False]:
            raise AssertionError("wrong protocol shapes: " + repr(records))
        metrics = json.loads((project / "metrics.json").read_text(encoding="utf-8"))
        if metrics["summary"]["model"]["requests"] < 1:
            raise AssertionError("primary request was not persisted to local metrics")
        report = {
            "jarSha256": hashlib.sha256(jar.read_bytes()).hexdigest().upper(),
            "independentJvm": "passed",
            "ordinaryQuestion": "passed",
            "ordinaryQuestionStopReviews": 0,
            "roleWireModels": models,
            "localMetrics": "passed",
            "realIntranetModelTested": False,
            "realWin7Tested": False,
        }
        (jar.parent / "p2-runtime-qa-results.json").write_text(
            json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print("P2_LOOPBACK_ASSERTIONS_OK requests=4 ordinary_qa_review_requests=0 metrics_recorded=true")
        print("REQUESTS=" + json.dumps(records, ensure_ascii=False))
        return 0
    finally:
        server.shutdown()
        server.server_close()
        thread.join(5)


if __name__ == "__main__":
    raise SystemExit(main())
