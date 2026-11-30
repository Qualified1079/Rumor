# Handoff — lifecycle rows, GossipEngine split finished, Moto + PC node over LAN (2026-11-30)

Windows machine, Moto `ZY22KP7F59` on USB (authorized), same LAN subnet as the PC (`192.168.12.x`). Everything below is on `main`.

## Closed this session

| Row → G | What |
|---|---|
| O229 → G92 | `MeshRuntime` owns its loops (child job); `stop()` ends them, double start is a no-op, restart works. `DebouncedHlcStore` writes through once its scope is dead. `MeshService` collectors run in a mesh scope `stopMesh()` cancels. |
| O247 → G93 | `:node` teardown is one idempotent `shutdown()` run by quit, a failed start, or a JVM shutdown hook. `StatusServer.start()` twice is a no-op. `SybilDriver` fixes (see trap below). |
| O250 → G94 | `GossipEngine.kt` split finished (2,091 → 1,057 lines): `TransferControl`, `MessageDeletion`, `BridgeTraffic` cherry-picked/applied from the subagent branch. Ingest and relay stay in the engine. |
| O238 → G95 | Backbone role uses last-known modes of held-link endpoints and holds a new role `ROLE_HOLD_ROUNDS = 2` rounds (24 s) before the radio sees it. `PersistenceReconciler.forget()` deleted (no caller). |
| O230 → G96 | `LanTransport` start/stop is per-generation (sockets, loops, claims, O166 counters). Peer loops back off instead of ending. New `Config.roundIntervalMs`. |

Also: `DirectAckDeliveryTest` race fixed (it drained B's scheduler once before the async auto-ACK existed).

## Traps hit this session — don't repeat

- **`messagesForExchange` is destructive** (`scheduler.take()`). Polling it to "check the beacon is queued" drained it; `SybilDriver` delivered 0/5 until fixed. Compose enqueues synchronously; no wait needed.
- **Don't rebuild `node.jar` under a running node.** The JVM lazily loads classes from the jar; overwriting it made `/send` throw (empty reply). Run nodes from a copy of the jar.
- **`MeshViewTracker.record` ignores a beacon that is not newer** than the held one — a test that re-records at the same timestamp sees nothing (vacuous pass). Advance the clock and assert `record()` returned true.
- **Backticks inside a double-quoted `--notes` to `backlog.py` run as shell commands.** Use single quotes or no backticks.
- **`MSYS_NO_PATHCONV=1` makes `taskkill //F` fail** — use `/F` with it set, `//F` without.
- **No git identity on this machine.** Commits use `git -c user.name=Claude -c user.email=noreply@anthropic.com` (matches history).

## Not done / open

- O229 is not reachable on the phone today: the app has no stop path but `onDestroy`, and the shell cannot stop a non-exported service. It becomes reachable with O115's lock action (lock → `stopMesh`, unlock → `startMesh`); user said skip for now.
- O238 not field-verified (needs 2+ phones forming Wi-Fi Direct groups; O223 is the field check). `ROLE_HOLD_ROUNDS = 2` is my choice, not a user-signed value.
- The subagent worktree `.claude/worktrees/agent-aecb9001a32b7dc91` and its branch are fully merged (its uncommitted `BridgeTraffic` move is applied as `b952d80`); safe to remove.
- A PC node may still be running: HTTP 8181, LAN `192.168.12.105`, data under this session's scratchpad `node1/`. Stop it via `netstat -ano | grep :8181` + `MSYS_NO_PATHCONV=1 taskkill /F /PID <pid>`.

## Next down the list

Tier 1 left is O208 (needs ~10 green real-wire CI runs), O209 (doc), and the large `[PART]` rows (O80/O93/O98/O100/O106/O107). Tier 2 code rows next: O243 (passphrase change zeroes the live key), O48 (bridge-asserted pubkey), O112 (hostile-input sweep), O232 (send-side transfer lifecycle).

**Needs the user:** O253 (liveness window values), O173 (sybil-capture decision).

## Later the same day: bridging shelved (user decision)

The user shelved Meshtastic/MeshCore bridging before v1 ("clean break"). Everything bridge-only is in `docs/shelved/bridging/` (code at original paths, `BRIDGING.md`, 16 backlog rows plus O47). Its README lists what was cut from shared code; `4b7cf61` is the last commit with bridging in place.
Effects: there is no unsigned ingest path any more (`SourceInvariantTest` invariant 1 pins it). `TrustLevel` is gone, and Room is v14 (`trustLevel` column dropped; debug builds wipe messages on upgrade). `:app` unit tests are plain JUnit 4 again.
**Open question for the user:** the Tier 3 "plugin platform chain" rows (O15 O23 O24 O25 O26 O49 O50 O81 O88, plus O54 and O103) describe a plugin system whose only code went into the shelf. They are still open.
