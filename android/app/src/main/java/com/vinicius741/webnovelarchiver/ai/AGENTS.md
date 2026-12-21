# AI

Applies to `ai/` and `feature/ai/`. Product behavior lives in `docs/ai/`.

- Never re-send a billable OpenRouter request on your own when its outcome is unknown (timeout, cancel, service stop, process death). Retry only statuses that mean the call was not billed (429/503/529, as `DecisionClient` does). The one exception is a single Azure content-filter retry with Azure excluded (`docs/ai/ai-content-filters.md`): that 4xx refusal is a known, unbilled outcome. AI job queues drop pending work on cancel; never replay it.
- A generated cover never replaces the displayed cover by itself. Save it as a version and switch only when the user picks a Use action.
- Score cache keys hash the whole decision request (`ChapterEvidencePlanning.cacheKey`). Editing a rubric's question text drops every cached score, so the next scan of every novel is billed again. Change questions only on purpose.
