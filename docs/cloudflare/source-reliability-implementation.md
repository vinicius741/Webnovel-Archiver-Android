# Source reliability

The design rationale lives in KDoc on `SourceReliabilityCoordinator`, `CloudflareBypassInterceptor`, `CloudflareWebViewSolver`, `GuardedJavascript` and `SourceUserAgent`. These points are not in the code:

- The WebView identity aims for signals that agree, not a disguised client. Do not spoof client hints or strip `X-Requested-With`.
- Nobody has tested against the live site whether the hidden WebView now passes Scribble Hub's challenge on its own. In the one phone log, the hidden WebView sat on the challenge for 20 s while the visible verification screen passed in 8 s. Keep `CloudflareSolveActivity` as the path for interactive checks.
- Why the phone's `evaluateJavascript` answers went missing is unknown. The emulator's WebView never reproduced it, so a clean emulator run is no reason to remove `GuardedJavascript`.
- Form POSTs run as a same-origin `fetch` inside the WebView, because `WebView.postUrl` cannot send the source's AJAX headers.
- The download queue owns the retry budget, so queue chapter fetches make one network attempt (`maximumAttemptsOverride = 1`). In-call retries would multiply with queue retries. Story sync keeps in-call retries because it has no durable scheduler.
- The verification screen waits for the requested page's expected content. A clearance cookie alone does not prove access.
