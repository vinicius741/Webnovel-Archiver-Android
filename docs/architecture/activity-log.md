# Activity log

- When something breaks on the phone, the owner exports the last hour from Settings → Share Activity Logs and sends the file. Record enough that the problem can be diagnosed from that file alone.
- At each new decision point, call `ActivityLog.record` with the story id and title plus the counts that explain the outcome. Never pass chapter text, a request body, a cookie, a token or a key.
- When a reader of the export needs a new event's meaning, add it to `ActivityLogExportPlanning.AGENT_INSTRUCTIONS`.
- Keep the export small enough to attach to an agent chat. A 1.1 MB, 7-day export was rejected as "too much context". Do not widen the one-hour window or raise the size cap to get more history.
