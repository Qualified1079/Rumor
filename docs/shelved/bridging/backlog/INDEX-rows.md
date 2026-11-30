# Bridge rows as they stood in docs/backlog/INDEX.md (2026-11-30)

| # | Item |
|---|------|
| O48 [ ] | **`[TODO/CODE]`** Bridge-asserted-pubkey constraint on synthetic userIds** |
| O168 [ ] | **`[TODO/CODE]`** `PluginCatalog.enable()` shows a bridge ON when the attach silently rolled back (audit #9) |
| O169 [ ] | **`[TODO/CODE]`** Plugin scopes have no `CoroutineExceptionHandler` — a bridge collector crash kills the process (audit #10) |
| O236 [ ] | **`[TODO/CODE]`** Plugin enabled state kept in catalog + registry, drifts (crash leaves ON, dead attach registered live, same-process restart never re-attaches) |
| O17 [ ] | **`[PART]`** Extend bridged content beyond direct peers (`BRIDGE_VOUCHED` trust level)** |
| O161 [ ] | **`[TODO/CODE]`** Bridged broadcasts never persisted — invisible in Feed, no Contact, gone on restart (audit #6) |
| O227 [ ] | **`[TODO/HW]`** Bridge crash isolation (O169) + honest attach result (O168) never exercised — needs a radio or a test-dep decision |
| O5 [ ] | **`[TODO/HW]`** Bridges — DM bridging** |
| O4 [ ] | **`[TODO/HW]`** Bridges — USB transport** |
| O8 [ ] | **`[TODO/HW]`** MeshCore v1/v2 firmware fallback** |
| O6 [ ] | **`[TODO/HW]`** Bridges — multi-channel selection UI** |
| O7 [ ] | **`[TODO/HW]`** Bridges — device picker** |
| O142 [ ] | **`[TODO/HW]`** Pre-ship check: verify Meshtastic + MeshCore bridges still work end-to-end (filed 2026-07-22, user request) |
| O119 [ ] | **`[TODO/HW]`** Bridge robustness pack (2026-07-18 audit; O5a-adjacent) |
| O174 [ ] | **`[TODO/HW]`** `MeshtasticBleClient.drainFromRadio()` lost-wakeup race (audit #17) |
| O175 [ ] | **`[TODO/HW]`** `MeshCoreBridge.onFrame` routes `PUSH_CODE_RAW_DATA` through the channel-msg decoder on an 11-byte floor (audit #18) |
