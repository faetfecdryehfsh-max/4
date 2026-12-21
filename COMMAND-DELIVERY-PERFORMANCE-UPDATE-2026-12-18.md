# Command delivery performance update — 2026-12-18

This update builds on the previous command-delivery repair and preserves the complete existing project tree. No feature folders or existing source files were removed.

## Additional changes
- Firebase child-listener replay now immediately ignores records not in PENDING or QUEUED state, avoiding unnecessary validation/claim work for historical, in-flight, and terminal records after listener attachment or reconnection.
- Accessibility command handoff executes immediately when the Firebase callback is already on Android's main looper, retaining a worker-thread fallback. This removes an unnecessary main-handler queue hop.
- Admin now watches each individual command record and displays RECEIVED/RUNNING/terminal state plus available timestamps, rather than only showing that the command was saved.
- The prior atomic claim, expiry checks, result records, duplicate protection, heartbeat, local HTTPS/PIN flow, all existing feature code, and WebRTC files remain in the archive.

## Verification limits
- ZIP integrity and source-level change checks are performed for this package.
- Gradle compilation and physical Android command-latency tests are not yet verified. Actual execution speed must be measured on the phone.
- Atomic command claim still depends on Firebase database rules allowing the device to transact on its own command record.
