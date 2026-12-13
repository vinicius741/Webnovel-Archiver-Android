# Characters and portraits

- No describing passage means no portrait. Stop before any text or image call; never let the model invent a face.
- Measured cost on a 277-chapter novel, with Claude Sonnet 5.5 as the text model:

| Action | Cost |
|---|---|
| Find characters (one text call, ~9k tokens in) | about $0.03 |
| Portrait passage scan (up to 16 Jev requests) | about $0.005 |
| Portrait prompt | about $0.02 |
| Portrait image, Meta Muse Image (the default) | $0.01 |
| Portrait image, Grok Imagine | $0.06 |
