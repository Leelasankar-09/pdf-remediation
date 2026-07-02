"""
Flask UI for the iText PDF accessibility remediation pipeline.

Wraps the existing Java/Maven Remediator without touching its code.
Run:
    source ../python/venv/bin/activate
    python app.py
Then open http://127.0.0.1:5050
"""
from __future__ import annotations

import os
import re
import shutil
import subprocess
import threading
import time
import uuid
from pathlib import Path
from queue import Queue, Empty
from typing import Dict, Optional

from flask import (
    Flask, render_template, request, jsonify,
    send_file, Response, abort,
)

UI_DIR = Path(__file__).resolve().parent
PIPELINE_ROOT = UI_DIR.parent
JAVA_DIR = PIPELINE_ROOT / "java"
OUTPUTS_DIR = PIPELINE_ROOT / "outputs"
UPLOADS_DIR = UI_DIR / "uploads"
UPLOADS_DIR.mkdir(parents=True, exist_ok=True)

STAGE_LINE = re.compile(r"\[Stage\s+(\d)\]")
DONE_LINE = re.compile(r"\[ALL DONE\]")
PDF_TYPE_LINE = re.compile(r"\[PDF Type\]\s+(\w+)")

# Load GEMINI_API_KEY from .env file if not already in the environment.
# Format: GEMINI_API_KEY=AIza...
def _load_env_file() -> Optional[str]:
    key = os.environ.get("GEMINI_API_KEY", "").strip()
    if key:
        return key
    env_file = UI_DIR / ".env"
    if env_file.exists():
        for line in env_file.read_text().splitlines():
            line = line.strip()
            if line.startswith("GEMINI_API_KEY="):
                val = line.split("=", 1)[1].strip().strip('"').strip("'")
                if val:
                    return val
    return None

GEMINI_API_KEY: Optional[str] = _load_env_file()

app = Flask(__name__, template_folder=str(UI_DIR / "templates"))
app.config["MAX_CONTENT_LENGTH"] = 200 * 1024 * 1024

JOBS: Dict[str, dict] = {}


def run_pipeline(job_id: str, pdf_path: Path, strip_tags: bool = False):
    job = JOBS[job_id]
    job["status"] = "running"
    job["started"] = time.time()

    env = os.environ.copy()
    if GEMINI_API_KEY:
        env["GEMINI_API_KEY"] = GEMINI_API_KEY

    exec_args = f"{pdf_path} --untag" if strip_tags else str(pdf_path)
    cmd = [
        "mvn", "-q", "exec:java",
        "-Dexec.mainClass=com.accessibility.Remediator",
        f"-Dexec.args={exec_args}",
    ]

    job["log_q"].put(f"$ cd {JAVA_DIR}")
    job["log_q"].put(f"$ {' '.join(cmd)}")

    proc = subprocess.Popen(
        cmd,
        cwd=str(JAVA_DIR),
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        bufsize=1,
    )
    job["proc"] = proc

    for raw in proc.stdout:
        line = raw.rstrip()
        job["log_q"].put(line)
        m = STAGE_LINE.search(line)
        if m:
            stage = int(m.group(1))
            if stage not in job["stages_done"] and stage != job["current_stage"]:
                if job["current_stage"]:
                    job["stages_done"].add(job["current_stage"])
                job["current_stage"] = stage
        if DONE_LINE.search(line):
            if job["current_stage"]:
                job["stages_done"].add(job["current_stage"])
            job["current_stage"] = None
        m_type = PDF_TYPE_LINE.search(line)
        if m_type:
            job["pdf_type"] = m_type.group(1)

    proc.wait()
    job["returncode"] = proc.returncode

    base = pdf_path.stem
    out_base = f"{base}_untagged_itext" if strip_tags else f"{base}_itext"
    final_pdf = OUTPUTS_DIR / out_base / "06_compliant.pdf"
    if proc.returncode == 0 and final_pdf.exists():
        job["status"] = "done"
        job["output_pdf"] = str(final_pdf)
        job["log_q"].put(f"[ok] output written: {final_pdf}")
    else:
        job["status"] = "error"
        job["log_q"].put(f"[err] pipeline failed (exit={proc.returncode})")

    job["finished"] = time.time()
    job["log_q"].put("__END__")


@app.route("/")
def index():
    return render_template("index.html")


@app.route("/upload", methods=["POST"])
def upload():
    if "pdf" not in request.files:
        return jsonify(error="no file"), 400
    f = request.files["pdf"]
    if not f.filename.lower().endswith(".pdf"):
        return jsonify(error="not a pdf"), 400

    job_id = uuid.uuid4().hex[:10]
    safe_name = re.sub(r"[^A-Za-z0-9._-]", "_", f.filename)
    job_upload_dir = UPLOADS_DIR / job_id
    job_upload_dir.mkdir(parents=True, exist_ok=True)
    saved = job_upload_dir / safe_name
    f.save(saved)

    JOBS[job_id] = {
        "id": job_id,
        "input_pdf": str(saved),
        "input_name": f.filename,
        "status": "queued",
        "log_q": Queue(),
        "current_stage": None,
        "stages_done": set(),
        "output_pdf": None,
        "returncode": None,
        "pdf_type": "",
    }

    strip_tags = request.form.get("strip_tags", "0") == "1"
    t = threading.Thread(target=run_pipeline, args=(job_id, saved, strip_tags), daemon=True)
    t.start()
    return jsonify(job_id=job_id)


@app.route("/stream/<job_id>")
def stream(job_id):
    job = JOBS.get(job_id)
    if not job:
        abort(404)

    def gen():
        while True:
            try:
                line = job["log_q"].get(timeout=30)
            except Empty:
                yield ": keepalive\n\n"
                continue
            if line == "__END__":
                yield f"event: end\ndata: {job['status']}\n\n"
                return
            stage = job["current_stage"] or 0
            done = ",".join(str(s) for s in sorted(job["stages_done"]))
            payload = line.replace("\n", " ")
            pdf_type = job.get("pdf_type", "")
            yield f"event: log\ndata: {{\"line\":{_json(payload)},\"stage\":{stage},\"done\":\"{done}\",\"pdfType\":\"{pdf_type}\"}}\n\n"

    return Response(gen(), mimetype="text/event-stream", headers={
        "Cache-Control": "no-cache",
        "X-Accel-Buffering": "no",
    })


def _json(s: str) -> str:
    import json
    return json.dumps(s)


@app.route("/download/<job_id>")
def download(job_id):
    job = JOBS.get(job_id)
    if not job or not job.get("output_pdf"):
        abort(404)
    out = Path(job["output_pdf"])
    if not out.exists():
        abort(404)
    download_name = Path(job["input_name"]).stem + "_accessible.pdf"
    return send_file(str(out), as_attachment=True, download_name=download_name,
                     mimetype="application/pdf")


@app.route("/status/<job_id>")
def status(job_id):
    job = JOBS.get(job_id)
    if not job:
        abort(404)
    return jsonify(
        status=job["status"],
        current_stage=job["current_stage"],
        stages_done=sorted(job["stages_done"]),
        returncode=job["returncode"],
        has_output=bool(job.get("output_pdf")),
        pdf_type=job.get("pdf_type", ""),
    )


if __name__ == "__main__":
    print(f"UI:        http://127.0.0.1:5050")
    print(f"Pipeline:  {JAVA_DIR}")
    print(f"Outputs:   {OUTPUTS_DIR}")
    if GEMINI_API_KEY:
        print(f"Gemini:    key loaded ({GEMINI_API_KEY[:8]}...)")
    else:
        print(f"Gemini:    NO KEY — set GEMINI_API_KEY in ui/.env or environment")
    app.run(host="127.0.0.1", port=5050, debug=False, threaded=True)
