# AI descriptions

- Generation returns a draft. Save nothing until the user taps Apply. Ask before generating over an applied description or a pending draft: every run is billed. New generators follow the same preview-then-apply pattern.
- Never change the source `description`. AI output lives in its own local-only `Story` fields.
- A sync rebuilds the `Story`. Carry every local-only AI field forward in both `StorySyncEngine` and `StorySyncMergePlanning`, or a sync silently drops it.
- Send novel text to a model only through `AiPromptSourceData`, so it stays data and never becomes instructions.
- Show, read aloud or send the synopsis through `AiDescriptionPlanning.activeDescription`, so every surface agrees. Exception: the description chapter scan uses only the source description, so the model never sees its own earlier draft.
- AI settings, the API key included, are device-local: not in `BackupExporter` full backups, kept by a same-device restore. A new device needs the key entered again.
