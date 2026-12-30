# v1 release gates

What must be true before the first tagged release. Pointers only: status lives in the rows (`python scripts/backlog.py show O259`; UI rows are in `UI_BACKLOG.md`). Tick a gate when its rows are closed or the remainder is explicitly cut.

## The values every gate is judged by

- **Autonomy:** works with all infrastructure dead, for as long as people have phones, computers and Rumor.
- **Security:** encryption, privacy, and fine control over how much you share.
- **Simplicity:** no implicit state machines, dead-end code or bloat; well-separated parts; nothing larger or more complex than it has to be.
- **Control:** everything is a setting the user can change: feed, battery, relaying. Native plugin support so the community can extend it.

## Build order for what v1 still lacks

1. [ ] **Blocking and filtering take effect.** Blocked people disappear from every screen (O259); block from a contact or message (O110); keyword filters are applied and editable (O67).
2. [ ] **Room settings and joining.** Declared encryption setting, optional everywhere (O217); per-room timers (O218); single-use invite joining (O216). O217 and O218 change the signed room format, so they land together and before release.
3. [ ] **Room screens.** One room type at three scales (O214): the public feed, private rooms and group chats. Create, join, post, roster and moderation (O187); say when a post will be dropped (O256); report in the same screens, reaching the room's moderators (O68).
4. [ ] **Terms, alerts and the gates below.** Terms and contact (O261); incoming-message notifications with content control (O260, O200).

## It delivers

- [ ] Wi-Fi Direct holds up across phones, restarts and home Wi-Fi: O98, O93, O94, O145
- [ ] Older messages still reach a peer that lacks them: O263
- [ ] A relay comes back after a power cut: O264

## Cannot be fixed after release

- [ ] Database upgrades keep user data: O116
- [ ] A lost phone is not a lost identity: O45
- [ ] Sent and received DMs stay readable: O262, settled with O38
- [ ] Version numbers tell builds apart across a wire break: O225
- [ ] Release signing key has offline copies: `PROJECT_KEYS.md`

## Identity and privacy on the device

- [ ] Keystore-wrapped identity: O20, O44
- [ ] Lock action and auto-lock: O115
- [ ] Wipe everything: O69

## Measured, not assumed

- [ ] Battery: O33
- [ ] A de-Googled ROM pass: O56

## Honest wording

- [ ] Privacy limits stated plainly, including rooms and message timers: O27, O51, O60, O214
- [ ] Docs match the code: O122, O188
- [ ] Source comments cleaned up: O141

## Not in v1

Plugins (O15, O24, O25) stay the way the community extends Rumor, after v1. Image classifiers (O81) can wait only while v1 rooms are text-only; if rooms carry images, O81 becomes a gate. Bridges are shelved (`shelved/bridging/`).
