# Metric trends

- Trend history travels only in the full ZIP backup. The JSON metadata backup leaves it out on purpose: it is derived data that syncing rebuilds, and it would bloat the JSON.
- Add a new snapshot field as nullable. Old history files then read it as null, and null means "not measured this sync", never zero, so charts show a gap instead of a fake point. No history migration is needed.
- A new engagement count needs only a `SourceMetricKind` value, parsing in the provider, and a place in the source's `featuredMetrics`. It is then recorded, charted and shown as a tappable chip with no model or UI change.
