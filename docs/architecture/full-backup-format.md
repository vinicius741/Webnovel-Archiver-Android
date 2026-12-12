# Full-backup ZIP format

- Full backups on the owner's phone must keep restoring. Keep reading every manifest version and every retired entry tree (`chapter_rewrites/` is still validated, then dropped).
- Restore fails closed. ZIP entries must match the manifest indexes exactly, and an older build rejects a newer manifest version or an unknown entry tree. Prefer that to a silent partial restore, and bump the manifest version when older builds would misread a change.
- Keep the manifest streamed. On the owner's library (about 305 stories and 33,000 chapters), the old whole-document `Map` parse needed about 167 MB of heap; streaming needs about 25 MB. Do not build a manifest-sized string or an untyped map. `FullBackupManifestBenchmarkTest` measures it on request.
