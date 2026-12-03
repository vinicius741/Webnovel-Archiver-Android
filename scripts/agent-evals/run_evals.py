#!/usr/bin/env python3
"""Small read-only agent eval: asks a headless Claude questions about the repo and grades the answers.

Usage: run_evals.py --repo PATH --label NAME [--model haiku] [--reps 3] [--out DIR]
Each run gets only Read/Grep/Glob, so it is cheap and cannot change the checkout.
"""
import argparse
import json
import re
import subprocess
import sys
import time
from pathlib import Path

TASKS_FILE = Path(__file__).with_name("tasks.json")
MAX_TURNS = 15
RUN_TIMEOUT_SECONDS = 240

SYSTEM_PROMPT = (
    "You answer questions about the Kotlin codebase in the current directory. "
    "Use Grep, Glob and Read to find the answer, then reply briefly."
)


def run_task(repo: Path, task: dict, model: str) -> dict:
    command = [
        "timeout", str(RUN_TIMEOUT_SECONDS),
        "claude", "-p", task["prompt"],
        "--model", model,
        "--output-format", "json",
        "--tools", "Read,Grep,Glob",
        "--max-turns", str(MAX_TURNS),
        "--no-session-persistence",
        "--setting-sources", "project",
        "--strict-mcp-config",
        "--disable-slash-commands",
        "--system-prompt", SYSTEM_PROMPT,
    ]
    started = time.monotonic()
    proc = subprocess.run(command, cwd=repo, capture_output=True, text=True)
    elapsed = time.monotonic() - started
    try:
        payload = json.loads(proc.stdout)
    except json.JSONDecodeError:
        return {"id": task["id"], "kind": task["kind"], "error": (proc.stderr or proc.stdout)[:300], "passed": False, "seconds": elapsed}
    answer = payload.get("result", "") or ""
    missing = [p for p in task["all_of"] if not re.search(p, answer, re.IGNORECASE)]
    usage = payload.get("usage", {})
    return {
        "id": task["id"],
        "kind": task["kind"],
        "passed": not missing,
        "missing": missing,
        "turns": payload.get("num_turns"),
        "cost_usd": payload.get("total_cost_usd"),
        "output_tokens": usage.get("output_tokens"),
        "input_tokens_total": (usage.get("input_tokens", 0) + usage.get("cache_read_input_tokens", 0) + usage.get("cache_creation_input_tokens", 0)),
        "seconds": round(elapsed, 1),
        "answer": answer,
    }


def summarize(runs: list[dict]) -> dict:
    def mean(key, subset):
        values = [r[key] for r in subset if r.get(key) is not None]
        return round(sum(values) / len(values), 4) if values else None

    out = {}
    for name, subset in [("all", runs)] + [(k, [r for r in runs if r["kind"] == k]) for k in sorted({r["kind"] for r in runs})]:
        out[name] = {
            "runs": len(subset),
            "pass_rate": round(sum(r["passed"] for r in subset) / len(subset), 3) if subset else None,
            "mean_turns": mean("turns", subset),
            "mean_cost_usd": mean("cost_usd", subset),
            "mean_input_tokens": mean("input_tokens_total", subset),
            "mean_seconds": mean("seconds", subset),
        }
    return out


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--repo", required=True, type=Path)
    parser.add_argument("--label", required=True)
    parser.add_argument("--model", default="haiku")
    parser.add_argument("--reps", type=int, default=3)
    parser.add_argument("--out", type=Path, default=Path("perf-runs/agent-evals"))
    parser.add_argument("--only", help="comma separated task ids")
    args = parser.parse_args()

    tasks = json.loads(TASKS_FILE.read_text())
    if args.only:
        wanted = set(args.only.split(","))
        tasks = [t for t in tasks if t["id"] in wanted]
    runs = []
    for rep in range(args.reps):
        for task in tasks:
            result = run_task(args.repo, task, args.model)
            result["rep"] = rep
            runs.append(result)
            print(f"[{args.label}] rep{rep} {task['id']}: {'PASS' if result['passed'] else 'FAIL'} turns={result.get('turns')} missing={result.get('missing')}", flush=True)
    report = {"label": args.label, "model": args.model, "reps": args.reps, "summary": summarize(runs), "runs": runs}
    args.out.mkdir(parents=True, exist_ok=True)
    (args.out / f"{args.label}.json").write_text(json.dumps(report, indent=2))
    print(json.dumps(report["summary"], indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
