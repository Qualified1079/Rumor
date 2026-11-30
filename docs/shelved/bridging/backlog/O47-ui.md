# O47 (from docs/UI_BACKLOG.md, folded into O143 until 2026-11-30)

| # | Item | Notes |
|---|------|-------|
| O47 | **`[TODO/UI]`** Per-message bridged-source label + metadata-leak banner** | Element's failure mode for 7 years (matrix/element-web#7823, still open): bridged rooms labelled only at room level, so users misremember which messages were E2E. Don't repeat it. Every bridged DM and broadcast in compose/contact-list/thread renders with a persistent "via <bridge>" label per message, not just per contact. Compose screen for a bridged contact carries a non-dismissable banner: "Messages to this contact pass through <bridge> and the bridge sees who you're talking to even though it can't read what." This holds under both bridging architectures (A and B) — Architecture B's content-E2E does not hide metadata. Add to S1/S2 ship-blocker checklist. |
