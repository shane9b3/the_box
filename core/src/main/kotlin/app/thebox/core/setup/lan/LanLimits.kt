package app.thebox.core.setup.lan

/** Named constants of the phone page's server (docs/design/m5-setup-settings.md §3.5, Appendix B). */
object LanLimits {
    const val PHONE_PORT_PREFERRED = 47100
    /** Random ports tried after [PHONE_PORT_PREFERRED] is taken (§3.5.2). */
    const val PORT_RANDOM_TRIES = 10
    const val PORT_RANDOM_FROM = 49152
    const val PORT_RANDOM_TO = 65535
    /** Wrong codes one address may send before the code rotates; twice this blocks the address (F2). */
    const val PAIR_MAX_WRONG = 5
    /** Wrong codes from all addresses that end the session: worst-case guess chance 30 / 10^6 (F2, 2026-11-09). */
    const val PAIR_MAX_WRONG_TOTAL = 30
    const val PAIR_IDLE_MS = 600_000L
    const val PAIR_MAX_MS = 1_800_000L
    const val NO_REQUEST_HINT_MS = 90_000L
    const val HTTP_MAX_HEADER_BYTES = 8_192
    const val HTTP_MAX_HEADERS = 40
    const val HTTP_MAX_JSON_BYTES = 65_536
    const val PHONE_UPLOAD_MAX_BYTES = 268_435_456L
    const val HTTP_SOCKET_TIMEOUT_MS = 15_000
    const val HTTP_MAX_SOCKETS = 6
    /** Concurrent connections one remote address may hold (F2): one host can never take every socket. */
    const val HTTP_MAX_SOCKETS_PER_ADDRESS = 4
    const val UPLOAD_CHUNK_BYTES = 65_536
    /** After a successful SETUP submission the server stays up this long so the phone can read the final state. */
    const val DONE_GRACE_MS = 5_000L

    // ---- (Phone editor commit 0, docs/design/m6-phone-editor.md §5, §6) CHANNEL_EDITOR sessions
    /** Paired: no authorised request from the paired phone for this long ends the session. */
    const val EDITOR_IDLE_MS = 1_200_000L
    /** Paired: no successful write (or playlist switch) for this long ends the session. */
    const val EDITOR_ACTIVITY_IDLE_MS = 3_600_000L
    /** Paired: the absolute cap, from the first pairing. */
    const val EDITOR_MAX_MS = 14_400_000L
    /** The TV's "Stop phone editing": the phone may read why for this long. */
    const val EDITOR_STOP_GRACE_MS = 2_000L
    const val EDITOR_READ_TIMEOUT_MS = 8_000L
    /** Concurrent reads per session. */
    const val EDITOR_READS_MAX = 2
    const val EDITOR_WRITE_WAIT_MS = 10_000L
    const val EDITOR_BODY_MAX = 16_384
    const val EDITOR_PAGE_MAX = 100
    const val EDITOR_GROUP_PAGE_MAX = 60
    const val EDITOR_NAMES_PAGE_MAX = 500
    const val EDITOR_KEYS_MAX = 500
    const val EDITOR_BLOCK_MAX = 100
    const val EDITOR_DELETE_MAX = 50
    const val EDITOR_NAME_MAX = 80
    const val EDITOR_QUERY_MAX = 100
    const val EDITOR_SNAPSHOTS_MAX = 4
    /**
     * (Code review 2026-11-29 nit) 20,000, not 60,000: an entry (22-char handle, `Entry`, map node, a stable key of up
     * to 120 characters) is about 130–350 B on ART (UTF-16 strings on API 25), so 60,000 could reach 15–20 MB on a Fire
     * TV Stick. The phone holds at most 12 pages × 60 rows plus 500 selected keys, so 20,000 (≈ 3–7 MB) is still
     * about 16× what it can address at once; an evicted handle answers `gone` and the page reopens.
     */
    const val EDITOR_HANDLES_MAX = 20_000
    const val EDITOR_RIDS_KEPT = 32
    const val EDITOR_WRITE_QUEUE_MAX = 4
    const val EDITOR_WRITE_BURST = 10
    const val EDITOR_WRITE_REFILL_MS = 1_000L
    const val EDITOR_OPENS_PER_MIN = 60
    const val EDITOR_VERSION_DEBOUNCE_MS = 1_000L
    const val EDITOR_GROUPS_MAX = 5_000
}
