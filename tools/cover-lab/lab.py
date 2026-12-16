#!/usr/bin/env python3
"""Cover Lab: a local bench for comparing AI cover prompts and image models.

Stage 0 (export) runs the app's own Kotlin evidence scan and prompt builder on a novel from a full
backup (CoverLabExportTest). Stage 1 asks a writer model for an image prompt, with the app's system
prompt or a variant. Stage 2 paints that prompt with one or more image models through OpenRouter.
Every prompt and image is saved under data/ with its exact inputs, so results can be compared,
rated and traced back. Standard library only.

    python3 tools/cover-lab/lab.py [--backup PATH] [--port 8765]
"""

from __future__ import annotations

import argparse
import base64
import glob
import json
import os
import random
import re
import subprocess
import threading
import time
import traceback
import urllib.error
import urllib.request
import uuid
import zipfile
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

LAB = Path(__file__).resolve().parent
REPO = LAB.parent.parent
DATA = LAB / "data"
CONTEXTS = DATA / "contexts"
PROMPTS = DATA / "prompts"
RUNS = DATA / "runs"
IMAGES = DATA / "images"
VARIANTS = LAB / "variants"
KEY_FILE = Path.home() / ".config" / "cover-lab" / "openrouter_key"
OPENROUTER = "https://openrouter.ai/api/v1"

# The app's request defaults (AiCoverPlanning).
APP_ASPECT, APP_RESOLUTION, APP_QUALITY = "2:3", "1K", "medium"
ASPECT_FALLBACKS = ["3:4", "9:16", "1:2", "auto"]
RESOLUTION_FALLBACKS = ["2K", "4K"]
QUALITY_FALLBACKS = ["standard", "low", "auto"]
FORMAT_FALLBACKS = ["jpeg", "jpg", "webp"]
WRITER_MAX_TOKENS = 16_000

for d in (CONTEXTS, PROMPTS, RUNS, IMAGES, VARIANTS):
    d.mkdir(parents=True, exist_ok=True)

LOCK = threading.RLock()
POOL = ThreadPoolExecutor(max_workers=6)
JOBS: dict[str, dict] = {}
STATE = {"backup": None, "library": [], "export": None}


# ---------------------------------------------------------------- utilities

def api_key() -> str:
    key = KEY_FILE.read_text().strip() if KEY_FILE.is_file() else ""
    if not key:
        raise RuntimeError(f"Put your OpenRouter key in {KEY_FILE}")
    return key


def now_ms() -> int:
    return int(time.time() * 1000)


def read_json(path: Path, default=None):
    try:
        return json.loads(path.read_text())
    except (OSError, ValueError):
        return default


def write_json(path: Path, value) -> None:
    tmp = path.with_suffix(path.suffix + ".tmp")
    tmp.write_text(json.dumps(value, indent=2, ensure_ascii=False))
    tmp.replace(path)


def http_json(method: str, url: str, body=None, timeout=300, auth=True):
    headers = {"Content-Type": "application/json", "X-Title": "Cover Lab (local)"}
    if auth:
        headers["Authorization"] = f"Bearer {api_key()}"
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as res:
            return res.status, json.loads(res.read() or b"{}")
    except urllib.error.HTTPError as err:
        raw = err.read()
        try:
            return err.code, json.loads(raw or b"{}")
        except ValueError:
            return err.code, {"error": {"message": raw[:500].decode(errors="replace")}}


def server_error(code: int, body) -> str:
    err = body.get("error") if isinstance(body, dict) else None
    msg = err.get("message") if isinstance(err, dict) else err
    meta = err.get("metadata") if isinstance(err, dict) else None
    raw = meta.get("raw") if isinstance(meta, dict) else None
    return f"HTTP {code}: {msg or body}" + (f" ({str(raw)[:300]})" if raw else "")


def clean_prompt(raw: str, max_chars: int = 8000) -> str | None:
    """Port of AiCoverPlanning.cleanGeneratedPrompt."""
    text = raw.strip()
    if len(text) >= 2 and text.startswith('"') and text.endswith('"'):
        text = text[1:-1]
    paras = [re.sub(r"\s+", " ", p).strip() for p in re.split(r"\n\s*\n", text)]
    text = "\n\n".join(p for p in paras if p)
    if len(text) > max_chars:
        cut = text[:max_chars]
        text = (cut.rsplit(" ", 1)[0] if " " in cut else cut).strip()
    return text if text.strip() and any(c != '"' for c in text) else None


# ---------------------------------------------------------------- backup + catalogs

def latest_backup() -> str | None:
    found = sorted(glob.glob(str(Path.home() / "Downloads" / "webnovel_full_backup_*.zip")), key=os.path.getmtime)
    return found[-1] if found else None


def load_backup(path: str) -> None:
    with zipfile.ZipFile(path) as z:
        manifest = json.loads(z.read("manifest.json"))
        names = set(z.namelist())
    covers = {c["storyId"]: c["path"] for c in manifest.get("coverFiles", []) if c.get("path") in names}
    library = []
    for s in manifest["library"]:
        chapters = s.get("chapters") or []
        library.append({
            "id": s["id"],
            "title": s.get("title") or s["id"],
            "author": s.get("author"),
            "downloaded": sum(1 for c in chapters if c.get("downloaded")),
            "chapters": len(chapters),
            "tags": (s.get("tags") or [])[:8],
            "cover": covers.get(s["id"]),
            "aiCover": bool(s.get("aiCoverPath")),
            "sourceCover": bool(s.get("coverUrl")),
        })
    library.sort(key=lambda s: s["title"].lower())
    STATE.update(backup=path, library=library)


CATALOG: dict[str, object] = {}


def image_catalog() -> list[dict]:
    if "images" not in CATALOG:
        code, body = http_json("GET", f"{OPENROUTER}/images/models", auth=False, timeout=60)
        if code != 200:
            raise RuntimeError(server_error(code, body))
        CATALOG["images"] = sorted(
            [{"id": m["id"], "name": m.get("name", m["id"]), "params": m.get("supported_parameters") or {},
              "pricing": m.get("pricing")} for m in body.get("data", [])],
            key=lambda m: m["id"])
    return CATALOG["images"]


def text_catalog() -> list[dict]:
    if "text" not in CATALOG:
        code, body = http_json("GET", f"{OPENROUTER}/models", auth=False, timeout=60)
        if code != 200:
            raise RuntimeError(server_error(code, body))
        CATALOG["text"] = sorted(
            [{"id": m["id"], "name": m.get("name", m["id"])} for m in body.get("data", [])
             if "text" in ((m.get("architecture") or {}).get("output_modalities") or ["text"])],
            key=lambda m: m["id"])
    return CATALOG["text"]


def enum_values(params: dict, name: str):
    """None = unsupported, [] = supported with unknown values."""
    if name not in params:
        return None
    p = params[name]
    return (p.get("values") or []) if isinstance(p, dict) else []


def preferred(params: dict, name: str, default: str | None, fallbacks: list[str]):
    """Port of AiCoverPlanning.preferredValue."""
    allowed = enum_values(params, name)
    if allowed is None or default is None:
        return None
    if not allowed or default in allowed:
        return default
    return next((f for f in fallbacks if f in allowed), None)


# ---------------------------------------------------------------- export (Kotlin)

def run_export(story_ids: list[str], mode: str, chapters: dict | None) -> None:
    log = DATA / "export.log"
    request = {
        "backup": STATE["backup"], "storyIds": story_ids, "outDir": str(CONTEXTS), "cacheDir": str(DATA / "cache"),
        "keyFile": str(KEY_FILE), "mode": mode, "chapters": chapters or {},
    }
    req_file = DATA / "export-request.json"
    write_json(req_file, request)
    STATE["export"] = {"status": "running", "storyIds": story_ids, "mode": mode, "startedAt": now_ms(), "log": ""}
    cmd = [str(REPO / "android" / "gradlew"), "-p", str(REPO / "android"), ":app:testInstrumentationUnitTest",
           "--tests", "*.CoverLabExportTest", "--rerun", "-i"]
    env = dict(os.environ, COVER_LAB_REQUEST=str(req_file))
    try:
        with open(log, "w") as out:
            proc = subprocess.run(cmd, cwd=REPO, env=env, stdout=out, stderr=subprocess.STDOUT)
        text = log.read_text(errors="replace")
        lines = [l for l in text.splitlines() if l.startswith("[") and "]" in l[:40]]
        STATE["export"].update(status="done" if proc.returncode == 0 else "failed", finishedAt=now_ms(),
                               log="\n".join(lines[-60:]) or text[-3000:])
    except Exception as err:  # noqa: BLE001
        STATE["export"].update(status="failed", log=str(err))
    finally:
        req_file.unlink(missing_ok=True)


def context(story_id: str) -> dict:
    ctx = read_json(CONTEXTS / f"{story_id}.json")
    if not ctx:
        raise RuntimeError(f"No exported context for {story_id}; export it first")
    if ctx.get("error"):
        raise RuntimeError(f"Export failed for {story_id}: {ctx['error']}")
    add_lab_styles(ctx)
    return ctx


# Lab-only preset proposed to replace Cel anime: the look the Nano benchmark converged on.
CINEMATIC_LABEL = "Cinematic anime"
CINEMATIC_DIRECTION = (
    "Paint semi-realistic anime key art as cinematic concept art: a richly textured digital painting with dense, "
    "visible brushwork, crisp clean linework and razor-sharp focus on the protagonist. Use high-contrast cinematic "
    "lighting with a bright rim light, deep rich shadows and vivid, saturated jewel tones.")


def add_lab_styles(ctx: dict) -> None:
    cel = (ctx.get("styles") or {}).get("CEL_ANIME")
    if not cel or "CINEMATIC_ANIME" in ctx["styles"]:
        return
    direction = cel["imagePrefix"].split("). ", 1)[1].split(" Use this rendering style throughout")[0]
    if direction not in cel["userTail"]:
        raise RuntimeError("Cel anime preset text changed; update add_lab_styles")
    ctx["styles"]["CINEMATIC_ANIME"] = {
        "label": CINEMATIC_LABEL,
        "userTail": cel["userTail"].replace(direction, CINEMATIC_DIRECTION),
        "imagePrefix": cel["imagePrefix"].replace(direction, CINEMATIC_DIRECTION).replace("(Cel anime)", f"({CINEMATIC_LABEL})"),
    }


# ---------------------------------------------------------------- prompt variants

# Reverses d92f51d2: the writer prompt as it was while Grok Imagine painted covers.
LEGACY_EDITS = [
    ("Ask for one 2:3 portrait image whose artwork fills the canvas to every edge.",
     "Ask for one flat 2:3 portrait illustration whose artwork fills the canvas to every edge."),
    ("from the text. Follow DESIGN_DIRECTION for the medium. Choose lighting and mood that suit\nthe genre. "
     "Separate the silhouette from a simpler background with clear value contrast.\nGive the protagonist a purposeful "
     "gesture and one story-specific visual focus. These choices must not introduce new story facts, so",
     "from the text. Medium, palette, lighting and mood are your design decisions: choose ones\nthat suit the genre "
     "and name them specifically. They must not introduce new story facts, so"),
    ("Finish with the setting, composition and lighting.", "Finish with the setting, composition, medium, palette and lighting."),
    ("from the edges, and a position clear of the subject's face or defining detail. Break lines only\nbetween whole "
     "words. For a single word, override any split or stacked layout and letter it\nonce, intact, across quiet space "
     "in the lower third with generous side margins.",
     "from the edges, and a position clear of the subject's face or defining detail. You may break\nthe title across "
     "lines without changing its wording."),
    ("The title is integrated into the artwork and shares its canvas", "The title is painted into the artwork and shares its canvas"),
    ("solid band or plaque under the image, which is the", "solid band or plaque under the illustration, which is the"),
]


# The app's writer prompt as of d92f51d2 (Dec 14), before the Nano lessons went into the app. Legacy and the
# variants/*.md edits are written against this text, so they keep working after the app prompt changes.
BASE_SYSTEM_PROMPT = (Path(__file__).resolve().parent / "base-system-prompt.txt").read_text()


def legacy_system(current: str) -> str:
    out = current
    for old, new in LEGACY_EDITS:
        if old not in out:
            raise RuntimeError(f"Legacy edit no longer applies; the app prompt changed near: {old[:60]!r}")
        out = out.replace(old, new)
    return out


BUILTIN_VARIANTS = {
    "legacy": "Grok-era writer prompt (before Dec 14): the writer picks medium and palette; no style preset.",
    "app": "Current app prompt (the writer plans for the chosen style; the app prepends the style paragraph).",
}


def variants() -> list[dict]:
    out = [{"id": k, "description": v, "builtin": True} for k, v in BUILTIN_VARIANTS.items()]
    for f in sorted(VARIANTS.glob("*.md")):
        text = f.read_text()
        first = text.splitlines()[0] if text else ""
        desc = first[2:].strip() if first.startswith("# ") else ""
        out.append({"id": f.stem, "description": desc, "builtin": False})
    return out


def variant_spec(variant: str, ctx: dict) -> dict:
    """System prompt, legacy flag and image-style handling for a variant.

    A file variant is markdown: an optional '# description' first line, an optional front block of
    `key: value` lines (base: app|legacy, style: prefix|suffix|none|writer, words: N) ending at '---',
    then either a full system prompt, or `@@ replace` sections that edit the base prompt:

        @@ replace
        <old text>
        @@ with
        <new text>
        @@ end
    """
    if variant == "app":
        return {"system": ctx["systemPrompt"], "legacy": False, "style": "prefix", "medium": "app"}
    if variant == "legacy":
        return {"system": legacy_system(BASE_SYSTEM_PROMPT), "legacy": True, "style": "none", "medium": "app"}
    path = VARIANTS / f"{variant}.md"
    if not path.is_file():
        raise RuntimeError(f"Unknown variant {variant}")
    lines = path.read_text().splitlines()
    if lines and lines[0].startswith("# "):
        lines = lines[1:]
    opts = {}
    if "---" in lines:
        head = lines[: lines.index("---")]
        if all(":" in l or not l.strip() for l in head):
            for l in head:
                if ":" in l:
                    k, v = l.split(":", 1)
                    opts[k.strip()] = v.strip()
            lines = lines[lines.index("---") + 1:]
    body = "\n".join(lines).strip("\n")
    base = opts.get("base", "app")
    legacy = base == "legacy"
    system = legacy_system(BASE_SYSTEM_PROMPT) if legacy else BASE_SYSTEM_PROMPT
    if "@@ replace" in body:
        for m in re.finditer(r"@@ replace\n(.*?)\n@@ with\n(.*?)\n@@ end", body, re.S):
            old, new = m.group(1), m.group(2)
            if old not in system:
                raise RuntimeError(f"Variant {variant}: text to replace not found: {old[:80]!r}")
            system = system.replace(old, new)
    elif body.strip():
        system = body
    return {"system": system, "legacy": legacy, "style": opts.get("style", "none" if legacy else "prefix"),
            "medium": opts.get("medium", "app")}


APP_MEDIUM_LINE = ("Plan the scene for this style. The app supplies the medium to the artist separately. "
                   "Omit medium and technique from your reply so the reader can change styles.")


def user_message(ctx: dict, style: str, design: dict, legacy: bool, medium: str = "app") -> str:
    tail = ctx["styles"][style]["userTail"]
    if medium == "include":
        if style != "FREE" and APP_MEDIUM_LINE not in tail:
            raise RuntimeError("The app's art-direction line changed; update APP_MEDIUM_LINE")
        tail = tail.replace(APP_MEDIUM_LINE, "Name this medium and its techniques in your prompt's opening sentence, "
                                             "and keep every later sentence consistent with it.")
    if legacy:
        # The Grok-era request had no medium line in DESIGN_DIRECTION.
        lines = tail.split("\n")
        tail = "\n".join(l for l in lines if not (l.startswith("Art direction: ") or l == "Choose a medium suited to the story."))
    tail = tail.replace(ctx["titleLayoutPlaceholder"], design["titleLayout"]).replace(ctx["compositionPlaceholder"], design["composition"])
    if legacy:
        tail = tail.replace("integrated into the scene itself", "painted over the scene itself")
    return ctx["sourceData"] + tail


def final_prompt(ctx: dict, scene: str, style: str, placement: str) -> str:
    instruction = ctx["styles"][style]["imagePrefix"].strip()
    if not instruction or placement in ("none", "writer"):
        return scene
    if placement == "suffix":
        return f"{scene}\n\n{instruction}"
    return f"{instruction}\n\n{scene}"


# ---------------------------------------------------------------- jobs

def new_job(kind: str, label: str) -> dict:
    job = {"id": uuid.uuid4().hex[:12], "kind": kind, "label": label, "status": "queued", "createdAt": now_ms()}
    with LOCK:
        JOBS[job["id"]] = job
    return job


def run_job(job: dict, fn, *args):
    def wrapper():
        job["status"] = "running"
        job["startedAt"] = now_ms()
        try:
            job["result"] = fn(*args)
            job["status"] = "done"
        except Exception as err:  # noqa: BLE001
            job["status"] = "failed"
            job["error"] = str(err)
            traceback.print_exc()
        job["finishedAt"] = now_ms()
    return POOL.submit(wrapper)


def write_prompt(spec: dict) -> dict:
    """Stage 1: ask the writer model for a prompt. spec: storyId, writer, variant, style, design, effort."""
    ctx = context(spec["storyId"])
    vs = variant_spec(spec["variant"], ctx)
    style = spec.get("style") or "PAINTERLY_ANIME"
    if vs["legacy"]:
        style = "FREE"
    messages = [
        {"role": "system", "content": vs["system"]},
        {"role": "user", "content": user_message(ctx, style, spec["design"], vs["legacy"], vs["medium"])},
    ]
    body = {"model": spec["writer"], "max_tokens": WRITER_MAX_TOKENS, "messages": messages,
            "reasoning": {"exclude": True, **({"effort": spec["effort"]} if spec.get("effort") else {})}}
    record = {
        "id": uuid.uuid4().hex[:12], "storyId": spec["storyId"], "title": ctx["title"], "writer": spec["writer"],
        "variant": spec["variant"], "style": style, "stylePlacement": spec.get("placement") or vs["style"],
        "design": spec["design"], "effort": spec.get("effort"), "createdAt": now_ms(), "batch": spec.get("batch"),
    }
    started = time.time()
    code, res = http_json("POST", f"{OPENROUTER}/chat/completions", body)
    record["seconds"] = round(time.time() - started, 1)
    record["usage"] = res.get("usage") if isinstance(res, dict) else None
    if code != 200:
        record["error"] = server_error(code, res)
    else:
        choice = (res.get("choices") or [{}])[0]
        content = ((choice.get("message") or {}).get("content") or "").strip()
        record["finishReason"] = choice.get("finish_reason")
        scene = clean_prompt(content, ctx.get("maxPromptChars", 8000))
        if not scene:
            record["error"] = "Empty prompt from the writer"
        else:
            record["scene"] = scene
            record["prompt"] = final_prompt(ctx, scene, style, record["stylePlacement"])
    write_json(PROMPTS / f"{record['id']}.json", record)
    if record.get("error"):
        raise RuntimeError(record["error"])
    return record


def paint(spec: dict) -> dict:
    """Stage 2: paint a prompt. spec: promptId or prompt+storyId, model, route, resolution, quality, effort."""
    prompt_rec = read_json(PROMPTS / f"{spec['promptId']}.json") if spec.get("promptId") else None
    prompt = spec.get("prompt") or (prompt_rec or {}).get("prompt")
    if not prompt:
        raise RuntimeError("Nothing to paint")
    model = spec["model"]
    catalog = {m["id"]: m for m in image_catalog()}
    params = (catalog.get(model) or {}).get("params") or {}
    route = spec.get("route") or "images"
    resolution = spec.get("resolution") or "app"
    res_value = preferred(params, "resolution", APP_RESOLUTION if resolution == "app" else resolution, RESOLUTION_FALLBACKS)
    request: dict
    if route == "chat":
        image_config = {"aspect_ratio": APP_ASPECT}
        if res_value:
            image_config["image_size"] = res_value
        request = {"model": model, "modalities": ["image", "text"], "image_config": image_config,
                   "messages": [{"role": "user", "content": prompt}]}
        if spec.get("effort"):
            request["reasoning"] = {"effort": spec["effort"]}
        url = f"{OPENROUTER}/chat/completions"
    else:
        request = {"model": model, "prompt": prompt}
        for key, value in (
            ("aspect_ratio", preferred(params, "aspect_ratio", APP_ASPECT, ASPECT_FALLBACKS)),
            ("resolution", res_value),
            ("quality", preferred(params, "quality", spec.get("quality") or APP_QUALITY, QUALITY_FALLBACKS)),
            ("output_format", preferred(params, "output_format", "png", FORMAT_FALLBACKS)),
        ):
            if value:
                request[key] = value
        refs = []
        for ref_id in spec.get("references") or []:  # earlier run ids, sent as style references
            ref = read_json(RUNS / f"{Path(ref_id).name}.json")
            raw = (IMAGES / ref["image"]).read_bytes()
            mime = "image/jpeg" if raw[:3] == b"\xff\xd8\xff" else "image/png"
            refs.append({"type": "image_url", "image_url": {"url": f"data:{mime};base64,{base64.b64encode(raw).decode()}"}})
        if refs:
            request["input_references"] = refs
        url = f"{OPENROUTER}/images"
    run = {
        "id": uuid.uuid4().hex[:12], "promptId": spec.get("promptId"), "storyId": spec.get("storyId") or (prompt_rec or {}).get("storyId"),
        "model": model, "route": route, "references": spec.get("references") or None,
        "request": {k: v for k, v in request.items() if k not in ("prompt", "messages", "input_references")},
        "prompt": None if prompt_rec and prompt == prompt_rec.get("prompt") else prompt,
        "createdAt": now_ms(), "batch": spec.get("batch"), "recipe": spec.get("recipe"), "label": spec.get("label"), "rating": None, "notes": "",
    }
    started = time.time()
    code, res = http_json("POST", url, request, timeout=600)
    run["seconds"] = round(time.time() - started, 1)
    run["usage"] = res.get("usage") if isinstance(res, dict) else None
    if code != 200:
        run["error"] = server_error(code, res)
    else:
        b64, media = None, None
        if route == "chat":
            message = ((res.get("choices") or [{}])[0].get("message") or {})
            images = message.get("images") or []
            url_value = ((images[0] if images else {}).get("image_url") or {}).get("url", "")
            if url_value.startswith("data:"):
                media = url_value[5:].split(";", 1)[0]
                b64 = url_value.split(",", 1)[1]
            run["text"] = (message.get("content") or "")[:2000]
        else:
            item = (res.get("data") or [{}])[0]
            b64, media = item.get("b64_json"), item.get("media_type")
            if not b64 and item.get("url"):
                with urllib.request.urlopen(item["url"], timeout=120) as r:
                    raw = r.read()
                b64 = base64.b64encode(raw).decode()
        if not b64:
            run["error"] = "No image in the response"
        else:
            raw = base64.b64decode(b64)
            ext = "jpg" if raw[:3] == b"\xff\xd8\xff" else "webp" if raw[8:12] == b"WEBP" else "png"
            run["image"] = f"{run['id']}.{ext}"
            run["mediaType"] = media
            (IMAGES / run["image"]).write_bytes(raw)
            run["dimensions"] = image_size(raw)
    write_json(RUNS / f"{run['id']}.json", run)
    if run.get("error"):
        raise RuntimeError(run["error"])
    return run


def image_size(raw: bytes):
    if raw[:8] == b"\x89PNG\r\n\x1a\n":
        return [int.from_bytes(raw[16:20], "big"), int.from_bytes(raw[20:24], "big")]
    if raw[:3] == b"\xff\xd8\xff":
        i = 2
        while i < len(raw) - 9:
            if raw[i] != 0xFF:
                i += 1
                continue
            marker = raw[i + 1]
            if marker in (0xC0, 0xC1, 0xC2):
                return [int.from_bytes(raw[i + 7:i + 9], "big"), int.from_bytes(raw[i + 5:i + 7], "big")]
            i += 2 + int.from_bytes(raw[i + 2:i + 4], "big")
    return None


def pick_design(ctx: dict, layout, composition, rng: random.Random) -> dict:
    layouts, comps = ctx["titleLayouts"], ctx["compositions"]
    li = rng.randrange(len(layouts)) if layout in (None, "", "random") else int(layout)
    ci = rng.randrange(len(comps)) if composition in (None, "", "random") else int(composition)
    return {"titleLayout": layouts[li], "composition": comps[ci], "layoutIndex": li, "compositionIndex": ci}


def run_batch(spec: dict) -> dict:
    """Writers x variants x styles x repeats prompts; each prompt painted by every image config.

    Every writer and variant in one repeat shares the same random design, so they are comparable.
    """
    batch = spec.get("batch") or uuid.uuid4().hex[:8]
    rng = random.Random(spec.get("seed") or time.time())
    image_specs = spec.get("images") or []
    stories = spec["storyIds"]
    futures = []
    for story_id in stories:
        ctx = context(story_id)
        for rep in range(int(spec.get("repeats") or 1)):
            design = pick_design(ctx, spec.get("layout"), spec.get("composition"), rng)
            for writer in spec["writers"]:
                for variant in spec["variants"]:
                    styles = ["FREE"] if variant_spec(variant, ctx)["legacy"] else (spec.get("styles") or ["PAINTERLY_ANIME"])
                    for style in styles:
                        pspec = {"storyId": story_id, "writer": writer, "variant": variant, "style": style, "design": design,
                                 "effort": spec.get("effort"), "placement": spec.get("placement") or None, "batch": batch}
                        job = new_job("write", f"{ctx['title'][:30]} · {variant} · {writer.split('/')[-1]} · {style}")
                        job["batch"] = batch

                        def chain(pspec=pspec):
                            rec = write_prompt(pspec)
                            for ispec in image_specs:
                                pj = new_job("paint", f"{rec['title'][:30]} · {ispec['model'].split('/')[-1]} · {rec['variant']}")
                                pj["batch"] = batch
                                run_job(pj, paint, {**ispec, "promptId": rec["id"], "batch": batch})
                            return {"promptId": rec["id"]}

                        futures.append(run_job(job, chain))
    return {"batch": batch, "prompts": len(futures)}


# ---------------------------------------------------------------- recipes (the simple UI)

GROK = {"model": "x-ai/grok-imagine-image-2.0", "route": "images", "resolution": "app", "quality": "medium"}
NANO = {"model": "google/gemini-nano-banana-3", "route": "images", "resolution": "app", "quality": "medium"}
NANO_2K = {"model": "google/gemini-nano-banana-3", "route": "images", "resolution": "2K", "quality": "medium"}
NANO_TUNED = {"model": "google/gemini-nano-banana-3", "route": "chat", "resolution": "2K", "quality": "medium", "effort": "high"}
DEEPSEEK = "deepseek/deepseek-v4.1-flash-1017"
NEON = "google/gemini-4-neon"

RECIPES = [
    {"id": "v3-neon-nano", "name": "Lessons + lighting fixes (Neon)", "detail": "Gemini 4 Neon writer, nano-v3 prompt, Nano Banana 3 at 2K",
     "writer": NEON, "variant": "nano-v3", "image": NANO_2K, "default": True},
    {"id": "v2-neon-nano", "name": "Lessons prompt (Neon)", "detail": "Gemini 4 Neon writer, nano-v2 prompt, Nano Banana 3 at 2K",
     "writer": NEON, "variant": "nano-v2", "image": NANO_2K, "default": False},
    {"id": "v2-deepseek-nano", "name": "Lessons prompt (DeepSeek)", "detail": "DeepSeek writer, nano-v2 prompt, Nano Banana 3 at 2K",
     "writer": DEEPSEEK, "variant": "nano-v2", "image": NANO_2K, "default": False},
    {"id": "old-grok", "name": "Old Grok pipeline", "detail": "DeepSeek writer, old prompt, Grok Imagine 2.0",
     "writer": DEEPSEEK, "variant": "legacy", "image": GROK, "default": True},
    {"id": "old-nano", "name": "Old prompt on Nano Banana 3", "detail": "Same prompt as the Grok one, painted by Nano Banana 3",
     "writer": DEEPSEEK, "variant": "legacy", "image": NANO, "default": True},
    {"id": "app-nano", "name": "Current app", "detail": "Gemini 4 Neon writer, current prompt + Painterly anime, Nano Banana 3",
     "writer": NEON, "variant": "app", "image": NANO, "default": True},
    {"id": "tuned-nano", "name": "Nano-tuned prompt", "detail": "Short brief from Google's guide, Nano Banana 3 at 2K with high thinking",
     "writer": NEON, "variant": "nano-v1", "image": NANO_TUNED, "default": True},
    {"id": "tuned-grok", "name": "Nano-tuned prompt on Grok", "detail": "The tuned brief, painted by Grok for reference",
     "writer": NEON, "variant": "nano-v1", "image": GROK, "default": False},
    {"id": "app-grok", "name": "Current app prompt on Grok", "detail": "Current prompt + Painterly anime, painted by Grok",
     "writer": NEON, "variant": "app", "image": GROK, "default": False},
]
EXPORT_LOCK = threading.Lock()


# App sources the exported context depends on. A context older than any of them is re-exported.
APP_AI = LAB.parent.parent / "android/app/src/main/java/com/vinicius741/webnovelarchiver/ai"
CONTEXT_SOURCES = [APP_AI / "AiCoverPlanning.kt", APP_AI / "CoverStyle.kt"]


def needs_export(story_id: str) -> bool:
    ctx = read_json(CONTEXTS / f"{story_id}.json")
    if not ctx or ctx.get("error"):
        return True
    exported = (ctx.get("exportedAt") or 0) / 1000
    return any(src.is_file() and src.stat().st_mtime > exported for src in CONTEXT_SOURCES)


def generate(story_id: str, recipe_ids: list[str], round_id: str) -> dict:
    """One round: recipes that share a writer and variant share one prompt, and all share one design."""
    if needs_export(story_id):
        with EXPORT_LOCK:
            if needs_export(story_id):
                run_export([story_id], "auto", None)
    ctx = context(story_id)
    design = pick_design(ctx, None, None, random.Random())
    groups: dict[tuple, list[dict]] = {}
    for rid in recipe_ids:
        r = next(x for x in RECIPES if x["id"] == rid)
        groups.setdefault((r["writer"], r["variant"]), []).append(r)
    futures = []
    for (writer, variant), recs in groups.items():
        def chain(writer=writer, variant=variant, recs=recs):
            rec = write_prompt({"storyId": story_id, "writer": writer, "variant": variant, "style": "PAINTERLY_ANIME",
                                "design": design, "effort": "low", "batch": round_id})
            for r in recs:
                run_job(new_job("paint", f"{ctx['title'][:30]} · {r['name']}"), paint,
                        {**r["image"], "promptId": rec["id"], "batch": round_id, "recipe": r["id"]})
        futures.append(run_job(new_job("write", f"{ctx['title'][:30]} · prompt {variant}"), chain))
    return {"round": round_id}


# ---------------------------------------------------------------- listing

def all_records(folder: Path) -> list[dict]:
    out = []
    for f in folder.glob("*.json"):
        rec = read_json(f)
        if rec:
            out.append(rec)
    out.sort(key=lambda r: r.get("createdAt", 0), reverse=True)
    return out


def usage_cost(rec: dict) -> float:
    u = rec.get("usage") or {}
    try:
        return float(u.get("cost") or 0)
    except (TypeError, ValueError):
        return 0.0


# ---------------------------------------------------------------- HTTP

class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):  # quiet
        pass

    def send(self, code: int, body, ctype="application/json"):
        data = body if isinstance(body, bytes) else json.dumps(body, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "max-age=3600" if ctype.startswith("image/") else "no-store")
        self.end_headers()
        self.wfile.write(data)

    def body(self) -> dict:
        n = int(self.headers.get("Content-Length") or 0)
        return json.loads(self.rfile.read(n) or b"{}") if n else {}

    def do_GET(self):
        url = urlparse(self.path)
        q = parse_qs(url.query)
        p = url.path
        try:
            if p in ("/", "/index.html"):
                return self.send(200, (LAB / "index.html").read_bytes(), "text/html; charset=utf-8")
            if p == "/api/state":
                return self.send(200, {
                    "backup": STATE["backup"], "keyFile": str(KEY_FILE), "hasKey": KEY_FILE.is_file() and bool(KEY_FILE.read_text().strip()),
                    "export": STATE["export"], "contexts": sorted(f.stem for f in CONTEXTS.glob("*.json")),
                    "variants": variants(),
                })
            if p == "/api/library":
                ctx_ids = {f.stem: read_json(f, {}) for f in CONTEXTS.glob("*.json")}
                lib = []
                for s in STATE["library"]:
                    c = ctx_ids.get(s["id"])
                    lib.append({**s, "context": None if not c else {
                        "error": c.get("error"), "mode": c.get("mode"), "chapters": c.get("chapters"), "phase": c.get("phase"),
                        "appearancePassages": c.get("appearancePassages"), "exportedAt": c.get("exportedAt")}})
                return self.send(200, lib)
            if p == "/api/key":
                code, res = http_json("GET", f"{OPENROUTER}/key", timeout=30)
                d = res.get("data") or {}
                return self.send(code, {k: d.get(k) for k in ("limit", "limit_remaining", "usage", "usage_daily")})
            if p == "/api/models":
                return self.send(200, {"images": image_catalog(), "text": text_catalog()})
            if p.startswith("/api/context/"):
                return self.send(200, context(p.rsplit("/", 1)[1]))
            if p == "/api/variant":
                vid = q.get("id", [""])[0]
                ctx = context(q["storyId"][0]) if q.get("storyId") else None
                raw = (VARIANTS / f"{vid}.md").read_text() if (VARIANTS / f"{vid}.md").is_file() else None
                resolved = variant_spec(vid, ctx)["system"] if ctx else None
                return self.send(200, {"id": vid, "raw": raw, "resolved": resolved})
            if p == "/api/recipes":
                return self.send(200, RECIPES)
            if p == "/api/votes":
                return self.send(200, read_json(DATA / "votes.json", []))
            if p == "/api/prompts":
                return self.send(200, all_records(PROMPTS))
            if p == "/api/runs":
                return self.send(200, all_records(RUNS))
            if p == "/api/jobs":
                with LOCK:
                    jobs = sorted(JOBS.values(), key=lambda j: j["createdAt"], reverse=True)[:300]
                return self.send(200, [{k: v for k, v in j.items() if k != "result"} for j in jobs])
            if p.startswith("/img/"):
                f = IMAGES / Path(p).name
                ctype = {"jpg": "image/jpeg", "webp": "image/webp"}.get(f.suffix[1:], "image/png")
                return self.send(200, f.read_bytes(), ctype)
            if p.startswith("/cover/"):
                sid = p.rsplit("/", 1)[1]
                story = next((s for s in STATE["library"] if s["id"] == sid), None)
                if not story or not story["cover"]:
                    return self.send(404, {"error": "no cover"})
                with zipfile.ZipFile(STATE["backup"]) as z:
                    raw = z.read(story["cover"])
                ext = story["cover"].rsplit(".", 1)[-1]
                return self.send(200, raw, {"jpg": "image/jpeg", "webp": "image/webp"}.get(ext, "image/png"))
            return self.send(404, {"error": "not found"})
        except Exception as err:  # noqa: BLE001
            traceback.print_exc()
            return self.send(500, {"error": str(err)})

    def do_POST(self):
        p = urlparse(self.path).path
        try:
            b = self.body()
            if p == "/api/export":
                if STATE["export"] and STATE["export"].get("status") == "running":
                    return self.send(409, {"error": "An export is already running"})
                threading.Thread(target=run_export, args=(b["storyIds"], b.get("mode", "auto"), b.get("chapters")), daemon=True).start()
                return self.send(200, {"ok": True})
            if p == "/api/generate":
                rid = time.strftime("%H%M%S-") + uuid.uuid4().hex[:4]
                job = new_job("round", f"round {rid}")
                run_job(job, generate, b["storyId"], b["recipes"], rid)
                return self.send(200, {"round": rid})
            if p == "/api/batch":
                return self.send(200, run_batch(b))
            if p == "/api/write":
                ctx = context(b["storyId"])
                b["design"] = b.get("design") or pick_design(ctx, b.get("layout"), b.get("composition"), random.Random())
                job = new_job("write", f"{ctx['title'][:30]} · {b['variant']} · {b['writer'].split('/')[-1]}")
                run_job(job, write_prompt, b)
                return self.send(200, job)
            if p == "/api/paint":
                jobs = []
                for model in b.get("models") or [b["model"]]:
                    job = new_job("paint", f"{model.split('/')[-1]} · {'custom' if b.get('prompt') else b.get('promptId')}")
                    run_job(job, paint, {**b, "model": model})
                    jobs.append(job)
                return self.send(200, jobs)
            if p == "/api/rate":
                path = RUNS / f"{Path(b['id']).name}.json"
                rec = read_json(path)
                for k in ("rating", "notes", "hidden"):
                    if k in b:
                        rec[k] = b[k]
                write_json(path, rec)
                return self.send(200, rec)
            if p == "/api/vote":
                votes = read_json(DATA / "votes.json", [])
                votes.append({**b, "at": now_ms()})
                write_json(DATA / "votes.json", votes)
                return self.send(200, {"ok": True})
            if p == "/api/variant":
                vid = re.sub(r"[^a-z0-9_-]", "-", b["id"].lower()).strip("-")
                if not vid or vid in BUILTIN_VARIANTS:
                    return self.send(400, {"error": "Pick a new name; app and legacy are built in"})
                (VARIANTS / f"{vid}.md").write_text(b["raw"])
                return self.send(200, {"id": vid})
            return self.send(404, {"error": "not found"})
        except Exception as err:  # noqa: BLE001
            traceback.print_exc()
            return self.send(500, {"error": str(err)})


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--backup", default=latest_backup())
    ap.add_argument("--port", type=int, default=8765)
    args = ap.parse_args()
    if not args.backup:
        raise SystemExit("No backup found; pass --backup PATH")
    load_backup(args.backup)
    print(f"Cover Lab: {len(STATE['library'])} novels from {args.backup}")
    print(f"Open http://127.0.0.1:{args.port}/")
    ThreadingHTTPServer(("127.0.0.1", args.port), Handler).serve_forever()


if __name__ == "__main__":
    main()
