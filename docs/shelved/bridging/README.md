# Bridging (shelved 2026-11-30)

Rumor used to carry messages to and from LoRa radios: Meshtastic and MeshCore, over BLE, broadcast-only. The user shelved it before v1: it was the original idea behind the app, but it added an unsigned ingest path, a second trust level and a plugin system, and it was only half-built. Nothing shipped, so nothing on the wire or on disk had to be kept compatible.

**This folder is a record, not a build.** Nothing here compiles or runs.

## What is here

- `code/` holds every file that existed only for bridging, at its original path. It includes the Android plugins, the plugin API in `:core`, `BridgeTraffic`, `BridgeVouched`, the plugin settings screen and the bridge tests.
- `BRIDGING.md` is the design doc. It covers Architecture A/B for encrypted bridging and the six security constraints.
- `backlog/` holds the 16 rows that were about bridges. It has their bodies and their INDEX lines as they stood (`INDEX-rows.md`), plus O47, the "via bridge" UI label.

## What was cut out of shared code

These are not in `code/`. Read them in git at **`4b7cf61`**, the last commit with bridging in place.

- `GossipEngine` had `injectFromPlugin`, `injectBridgedDm`, `composeBridgeVouched`, `outboundBridgedDm` and the `BRIDGE_UNSIGNED` / `MessageSource.LOCAL_BRIDGE` ingest gate. Relay, manual relay, offers and by-id serving each had their own BRIDGED refusal.
- `DirectMessaging.composeDirect` had a branch that encrypted through a registered `DmEnvelope` and emitted the ciphertext to the plugin instead of the mesh.
- `TrustLevel` (`VERIFIED` / `BRIDGE_VOUCHED` / `BRIDGED`) was on `RumorMessage`. It was persisted as `MessageEntity.trustLevel` (Room v12 to v13; dropped in v14).
- `MessageType.BRIDGE_VOUCHED` (`"bridge_vouched"`) and its `TrafficClass` and TTL mappings.
- `MeshGraph` / `AppModule` had a `DmEnvelopeRegistry`. `MeshService` declared the two plugins, and `MeshController` had the plugin toggles.
- The simulator's `no-bridged-rerelay` scenario assertion and decision O11.
- The `:app` Jazzer/JUnit 5 setup. It existed only for the bridge codec fuzzers.

Retired names are in `docs/RENAMED_FIELDS_NEVER_REUSE.md`: `"bridge_vouched"`, `rumor-bridge-vouched-v2:` and `"bridge_unsigned"`.

## If it comes back

- **Keep every inbound message Ed25519-verified.** The old design let a local plugin mark traffic `"bridge_unsigned"` to skip verification. That was the riskiest code in the trust model, and one forged source flag away from a bypass. Prefer `BRIDGE_VOUCHED`-style messages, which the bridge signs with its own Rumor key.
- **Never re-relay unsigned foreign traffic, and never re-sign it as the bridge's own.** Re-signing launders content the bridge never received.
- **Derive synthetic userIds from the radio-asserted pubkey (O48).** Keep name-derived channel ids in their own namespace (e.g. `meshcore:name:<hash>`). Channel frames carry no key: MeshCore sends `"name: text"`, and Meshtastic only the node number.
- **Encrypted bridging: start from `BRIDGING.md` § Security constraints.** Architecture B passes the envelope through, so the bridge sees only ciphertext.
- **Prove a plugin system needs to exist before rebuilding one.** The old one had exactly two plugins, both bridges, and three open bugs about its enable state drifting (O168, O169, O236).
