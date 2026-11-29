# 2026-11-29 — Channel editor on the phone (owner request; lead rulings on the design and its review)

Owner request (verbatim): "I would like to add the channel editor to the html phone part, where we can scan a qr and
then have the full playlist editable on a phone so it is easier to do and also watch a channel on the tv while we do
it, while changing it updates live on the app, we should be able to hide groups, add custom groups move channels to
custom or other groups, we should have a drag handle to move channel orders same for groups. i would also like the all
the htrml pages to be themed more like the app and add a logo in the upper left"

Design: `docs/design/m6-phone-editor.md` (proposal → adversarial review
`docs/review/2026-11-29-phone-editor-design-review.md`, approve with fixes → revision, all 2026-11-29). The TV
channel editor (`docs/decisions/2026-10-18-channel-editor.md`) stays as it is; the phone is a second front end over
the same `ChannelEditorRepository`.

## Rulings

Made by the lead; the owner can reverse any of them.

1. **New `PhonePurpose.CHANNEL_EDITOR`**, entered from Settings › Channels and groups › Edit on your phone. The phone
   page edits one playlist and has its own playlist picker; the API lists playlists by id, name and count only.
   `SettingsRoute.PhoneSetup` gains a dedicated `playlistId` field (not a reuse of `browse`).
2. **Custom groups are `channel_group` rows** with `custom = 1` and a `u:` key (library.db v7). Every reader sees them
   unchanged; the refresh purge skips them; deleting one sends its channels back to their provider groups; backup
   carries a `custom_group` record. Create and delete are on the phone only in v1; the TV shows them (with a "Custom"
   chip in the TV editor) and can move channels into, hide, rename, lock and reorder them.
3. **Every phone edit is `ChannelEditorRepository.write(…, WriteOrigin.PHONE)`**, so the guide, the Groups panel and
   the TV editor update through their existing change feeds. Reorders from the phone are anchor writes
   (`PlaceChannels`, `PlaceGroups`). The phone learns about TV-side changes from a `version` counter on the existing
   1 s `/api/state` poll; no WebSocket, no long-poll.
4. **Parental.** With a PIN set, the phone always acts as a locked session, whatever the TV's state: locked content is
   not listed and cannot be addressed (a locked-out target answers "gone", never "refused"), and nothing on the phone
   lowers a lock. With **no PIN set** there is no protection to bypass: the phone uses the access a TV session without
   a PIN has (`ParentalState.access`: FILTERED_NO_PIN or OPEN), so the owner sees the same groups on both, and no
   phone text mentions a PIN. The phone never locks, unlocks, resets, favourites or sets numbers.
5. **No stable keys on the wire.** Rows are addressed by per-session HMAC handles; writes carry a client `rid` and are
   idempotent. Lists are server-side snapshots, paged; the phone list is a virtual list.
6. **Defaults for the owner's open questions**: a new group goes to the top; no auto-leave after pairing (Keep watching
   is focused); limits 4 h in total, 20 min without the paired phone, 60 min without an edit (an edit = a successful
   write); no channel logos on the phone in v1.
7. **Theme**: all phone pages move to the app's dark tokens with the white wordmark (inline SVG) top-left; every
   existing element id and behaviour stays; ≤ 3 sub-resources per page (the LAN server's 4-sockets-per-address cap).

## U-S7 amended (scoped exception)

U-S7 (code review 2026-10-16) says the LAN server runs only while the phone screen is shown and the app is started.
For **CHANNEL_EDITOR only**, a paired session outlives the QR screen (Back or Keep watching leave it running) so the
owner can watch while editing. Accepted on these conditions, which the design makes mandatory:
- **B5**: ON_STOP (Home, standby, HDMI off), `close()` and starting any other phone task stop the server at once; only
  the TV's "Stop phone editing" uses a 2 s grace, and that delayed stop checks the session identity.
- **S1**: once paired, only the paired phone's authorised requests move the idle clocks; other LAN hosts cannot keep a
  session alive.
- **S15**: no backup plumbing in an editor session (no `backupFlow.attach`, carried download offers deleted,
  `/api/download/*` only for the backup and logs purposes).
- A small "Phone editing" chip shows on the TV while a session is live (never over full-screen playback), the Settings
  row says "Connected · {ip}", and Stop ends it.

## Reviewer rulings adopted
All blockers B1–B5 and should-fix S1–S17 with the reviewer's fixes (re-checked against the code; refinements in the
design's §14), and nits N1–N10:
- B1 BACK on the connected QR screen keeps the session (`LEAVE_KEEP`). B2 page sub-resource budget, inline wordmark.
  B3 HMAC handles, GONE for locked-out targets. B4 outcome classes (landed / did not land / unknown), `rid` dedupe,
  stale-reopen check. B5 graceful stop only from the TV's Stop, with a session identity check.
- S2 reads run async with a timeout that really answers; S4 the chip collects its own distinct flow; S5 server-side
  version debounce and a phone reopen throttle; S6 "ended" only on 410/401; S7 decreasing `sort_index` for custom
  groups, order rewrite only when needed, `g.id` tie-breaker in `GroupDao`; S8 the guide moves to All when its group
  disappears; S9 purged provider groups in the delete check; S12 CSSOM-only JS; S13 a prefs-signature gate; S14 hide
  rules checked on create/rename; S16 tests; S17 the body does not scroll (iOS 15 kept).

## Scope cuts (v1)
- No channel numbers on the phone (removes the clash-name leak, S3).
- Select all only inside a group view, not in All channels or search.
- No keyboard grip mode; the ⋯ Move up / down / top / bottom / position menu is the accessible fallback.
- The "Phone editing" chip is not drawn over full-screen playback at all (guide, settings and other chrome only).
- No logos; no PIN entry on the phone; no create/delete of custom groups on the TV editor.

## Commit 0 (lead, 2026-11-29)
Contracts only, no behaviour, as the design's §11.1 lists them. Then WP-A (core API + lifetime, Opus), WP-B (data +
custom groups, Opus), WP-C (phone pages + theme, Sonnet, drag reviewed by Opus), WP-D (TV UI, Sonnet), in parallel,
then integration on the emulator, code review, fix pass and the release gates of the design's §9.
