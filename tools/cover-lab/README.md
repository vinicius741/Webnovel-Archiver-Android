# Cover Lab

A local page for comparing AI cover pipelines (prompt writer + image model) on real novels from a full backup.

```sh
python3 tools/cover-lab/lab.py            # newest ~/Downloads/webnovel_full_backup_*.zip
python3 tools/cover-lab/lab.py --backup PATH --port 8765
```

Open http://127.0.0.1:8765/, pick a novel, tick the pipelines, press Generate.

- The OpenRouter key is read from `~/.config/cover-lab/openrouter_key` (outside the repo, mode 600). It is never printed.
- The first run on a novel prepares it with the app's own code: `CoverLabExportTest` (a skipped-by-default JVM test) runs the Jev chapter scan and the real prompt builder, so the lab sends exactly what the app would send.
- Pipelines ("recipes") are defined in `RECIPES` in `lab.py`. Prompt variants live in `variants/*.md` as edits to the app's writer prompt; `legacy` rebuilds the writer prompt from before the style presets (commit d92f51d2).
- Everything generated (prompts, images, ratings) is kept in `data/`, which is git-ignored.
