# PDF Remediation

A PDF accessibility remediation tool. Takes any PDF (tagged, partially tagged,
or fully untagged) and produces an Adobe-compliant accessible PDF.

> For a high-level overview of what this project does and how it works, see
> `PDF_Accessibility_Pipeline_Presentation.pptx` in the repo root.

## Structure

```
accessibility-pipeline/
  java/       iText/Java pipeline (canonical) — Stage1 inspect -> Stage2 plan
              -> Stage3 inject -> Stage4 alt text -> Stage5 metadata
              -> Stage6 compliance
  python/     legacy reference pipeline + accuracy-scoring scripts
  ui/         Flask web UI that wraps the Java pipeline
  samples/    sample input PDFs for testing
```

The Java pipeline is the primary implementation. The Python pipeline is kept
as a reference baseline for accuracy comparisons.

## Prerequisites

- Java 17+ and Maven
- Python 3.10+
- A Gemini API key (used for page-layout classification and alt text
  generation). Without it, the pipeline still runs but falls back to a
  weaker font-ratio heuristic and skips alt text.

## Setup

1. Clone the repo and `cd` into it.

2. Build the Java pipeline:
   ```
   cd accessibility-pipeline/java
   mvn -q compile
   ```

3. Set up the Python environment (used by the web UI and accuracy scripts):
   ```
   cd accessibility-pipeline/python
   python3 -m venv venv
   source venv/bin/activate
   pip install -r requirements.txt
   ```

4. Provide your Gemini API key. Either:
   - export it in your shell: `export GEMINI_API_KEY=<your-key>`, or
   - create `accessibility-pipeline/ui/.env` with:
     ```
     GEMINI_API_KEY=<your-key>
     ```
     (only needed for the web UI; the CLI reads it from the environment)

## Running

### CLI (Java pipeline directly)

From `accessibility-pipeline/java`:
```
GEMINI_API_KEY=<your-key> mvn -q exec:java \
  -Dexec.mainClass=com.accessibility.Remediator \
  -Dexec.args="<path_to_input.pdf>"
```

Optionally append stage numbers to run only a subset, e.g.
`-Dexec.args="foo.pdf 4 6"` runs only Stage 4 and Stage 6.

Output is written to `accessibility-pipeline/outputs/<input_basename>_itext/`:
- `01_inspection.json` — source structure snapshot
- `02_tag_plan.json` — tagging plan
- `03_injected.pdf` — new tags injected
- `04_alt_enriched.pdf` — Gemini alt text applied
- `05_metadata.pdf` — Title/Lang/DisplayDocTitle set
- `06_compliant.pdf` — final output

### Web UI

From `accessibility-pipeline/ui` (with the Python venv active):
```
python app.py
```
Then open http://127.0.0.1:5050, upload a PDF, and download the remediated
result once processing finishes.
