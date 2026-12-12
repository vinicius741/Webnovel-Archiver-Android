# AI usage and cost tracking

- Record every billed OpenRouter response with `AppRepository.recordAiUsage`, billed empty replies and retries included. Give all calls of one user action the same `operationId`, so they show as one row.
- Keep provider money as decimal strings and `BigDecimal`. Never route it through `Double`.
- A missing cost is unknown, not zero: show **Cost unavailable** and count it apart. A failed request with no receipt is not assumed billed.
- Never store prompts, generated text, images or the API key in the ledger.
- A failed receipt write must not fail the generation.
- If the ledger cannot be read (I/O error, unsupported schema), block writes until a refresh succeeds. Never overwrite the unreadable file.
- The ledger is device-local: left out of exported backups, kept by a same-device full restore.
- The live key counters use the normal inference key, not an OpenRouter management key.
