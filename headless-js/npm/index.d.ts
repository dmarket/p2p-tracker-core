// Types of @dmarket/p2p-tracker-headless.
//
// Written by hand: the declarations the compiler generates cannot say what the functions return (a union keyed by
// `type`, a record of deadlines, `string | null`), and they declare the web extension's exports too, which this
// package's entry does not have. A change to what a function returns changes this file in the same commit.
//
// Times are epoch milliseconds, durations milliseconds, ids strings. A field the library has no value for is
// `null`, never missing.

declare const trackerHandle: unique symbol;

/**
 * Identifies one tracker. An empty frozen object with no prototype: it carries nothing, and the tracker it stands
 * for stays inside the library.
 */
export interface TrackerHandle {
    readonly [trackerHandle]: never;
}

declare const proverPoolHandle: unique symbol;

/** Identifies one prover pool. Carries nothing. */
export interface ProverPoolHandle {
    readonly [proverPoolHandle]: never;
}

declare const rateGuardHandle: unique symbol;

/** Identifies the process's edge rate guard. Carries nothing. */
export interface RateGuardHandle {
    readonly [rateGuardHandle]: never;
}

/** Where a line given to a pool's `onProverLine` comes from: a prover process's output, or the pool's own line about one. */
export type ProverLineStream = "stdout" | "stderr" | "host";

/** The options of `createProverPool`. */
export interface ProverPoolOptions {
    /** Proof slots, and the most prover processes that exist at once, idle ones included. 1 to 16, 1 by default. */
    size?: number;
    /** Issuance protocol. Proxy requires an enabled, routed notary and proxy-capable assets; no fallback. */
    mode?: "mpc" | "proxy";
    /** direct (default) or proxy-only egress; notaryUrl is the Worker frontend for egress. Requires capable assets. */
    transport?: "direct" | "egress";
    /** The notary every proof goes to, and the one each upgrade is signed for; `defaultNotaryUrl()` by default. */
    notaryUrl?: string;
    /** Proofs one prover process serves before it is ended, 1 to 5 (1 by default); all of one tracker's. */
    proofsPerChild?: number;
    /** The prover's MPC threads per process, 1 to 16 (2 by default). */
    threadCount?: number;
    /** Where the prover's `pkg/` and `transport/` are; this package's directory by default. */
    assetsDir?: string;
    /** From a proof's start to its process asking for the upgrade headers; 30 000 by default. Starts when a slot is granted. */
    connectDeadlineMs?: number;
    /** From that ask to the proof's answer; 240 000 by default. */
    sessionDeadlineMs?: number;
    /** Each line of a prover process's output, and each of the pool's own lines (a JSON object), redacted. */
    onProverLine?: (stream: ProverLineStream, line: string) => void;
    /** The clock, in epoch milliseconds; the system clock by default. */
    nowMs?: () => number;
}

/** Why a request is where it is: waiting for a slot, holding one, or failing and waiting to be tried again. */
export interface ProofRequestState {
    /** The `accountLabel` of the tracker that asked. */
    readonly accountLabel: string;
    readonly dealId: string;
    readonly kind: "status" | "hold_expiry";
    /**
     * The Steam read the proof is of, its axis (`trade_offer`, `trade_status`, …): two requests of one deal and kind on
     * different axes are two requests. `null` for a read this version does not know.
     */
    readonly read: string | null;
    readonly state: "queued" | "proving" | "failing";
    /** When the deal behind the request is due; `null` when it has none (ordered last, never `atRisk`). */
    readonly deadlineMs: number | null;
    /** 1-based place while `queued`, else `null`. */
    readonly position: number | null;
    /** From the requests ahead and `recentProofDurationMs`; `null` while no duration is known. */
    readonly predictedFinishMs: number | null;
    /** Whether the request is predicted to end too close to its deadline; `false` without a deadline. */
    readonly atRisk: boolean;
    /** When the request entered the queue. */
    readonly sinceMs: number;
}

/** What a prover pool holds right now. Never carries a credential or a proxy. */
export interface ProverPoolState {
    readonly size: number;
    /** Prover processes alive now, idle included; at most `size`. */
    readonly processes: number;
    /** Requests holding a slot. */
    readonly running: number;
    /** Requests waiting for one. */
    readonly queued: number;
    /** The process-wide notary backoff, while one is in force. */
    readonly notaryBackoffUntilMs: number | null;
    /** Median duration of the pool's recent proofs (the last 20); `null` before the first. */
    readonly recentProofDurationMs: number | null;
    /** Every request queued, running or failing, in grant order. */
    readonly requests: readonly ProofRequestState[];
}

/** What the process's rate guard holds right now. */
export interface RateGuardState {
    /** 429 answers of every tracker's DMarket requests in the last 10 s. */
    readonly answers: number;
    /** DMarket requests of every tracker in flight now. */
    readonly inFlight: number;
    /** While every tracker's requests are held: when they resume. */
    readonly holdUntilMs: number | null;
}

export interface HeadlessTrackerOptions {
    /** Where each Steam account's loop state is kept. The pushed secrets are never written there, or anywhere. */
    dataDir: string;
    /** The DMarket gateway; `defaultBaseUrl()` by default. */
    baseUrl?: string;
    /** `false` for an account that only buys: no Steam offer is created or cancelled. `true` by default. */
    steamWrites?: boolean;
    /** The notary proofs go to; `defaultNotaryUrl()` by default. With a `proverPool`, it must be the pool's own `notaryUrl`: a different one is refused. */
    notaryUrl?: string;
    /**
     * The process's prover pool, the same handle for every tracker: with it the tracker proves, through the pool; without
     * it, it makes none. `prover` and `onProverLine` moved to `createProverPool`: passing either throws.
     */
    proverPool?: ProverPoolHandle;
    /**
     * The host's name for this tracker, carried on every event and in the pool's requests; never sent to DMarket.
     * 1 to 64 of `[A-Za-z0-9._-]`; `"default"` when unset. Unique among the open trackers of one `proverPool`: a
     * second tracker with the label of an open one is refused naming `accountLabel`. A stopped tracker frees its label.
     */
    accountLabel?: string;
    /** Delay of the first cycle after `start`, in ms; 0 by default. `start`'s `startDelayMs` replaces it. */
    startDelayMs?: number;
    /** The process's edge rate guard (`createRateGuard`), the same handle for every tracker: a value that is not a guard handle is refused. */
    rateGuard?: RateGuardHandle;
    /** Each of the loop's events, as a JSON string with no secret in it. */
    onEvent?: (json: string) => void;
    /**
     * How each proof ended, before the loop's event about it. Also called for each failure of a request that is
     * `failing` and stays in flight (`failure` is then set, and the request is not over).
     */
    onProofOutcome?: (outcome: ProofOutcome) => void;
    /** The clock, in epoch milliseconds; the system clock by default. */
    nowMs?: () => number;
    /**
     * `true` to fail closed without a Steam proxy from the start: for a host that knows this account uses one, as
     * after a restart (the proxy is held in memory only; the host remembers the fact and sets this). No token is held
     * without a proxy: a push that would leave none held (none named and none held, or `proxy: null`) rejects with an
     * `Error` coded `steamProxyRequiredCode()` and changes nothing. With no token held the tracker sends no heartbeat
     * and makes no Steam call and no proof, so nothing reaches Steam, directly or otherwise. (The Steam transport and the
     * prover refuse to go direct as well, a backstop a host does not see in practice.) The host hears `SteamProxyMissing`
     * (ended by `SteamProxyRecovered`), and the state says `steamProxy: "none"`, `steamProxyRequired: true` meanwhile.
     * Needs a prover pool in mode `mpc`.
     *
     * `false` by default: the proxy is optional, but the tracker pins itself to one the first time it holds one
     * (`proxy: null` then rejects coded `steamProxyLockedCode()`), for as long as it runs.
     */
    requireSteamProxy?: boolean;
}

/** What became of a pushed key compared with the one held before it. */
export type KeyChange = "FIRST" | "SAME" | "ROTATED" | "REPLACED";

/** A Trading API key push's result. No case carries the secret key. */
export type TradingApiKeyPushResult =
    | { readonly type: "held"; readonly publicKey: string; readonly change: KeyChange }
    | { readonly type: "invalid"; readonly reason: string }
    | {
          readonly type: "accountChanged";
          readonly publicKey: string;
          readonly heldPublicKey: string;
          readonly linkedSteamId: string;
          readonly keyLinkedSteamId: string | null;
      }
    | { readonly type: "unverified"; readonly publicKey: string; readonly reason: string };

/** A Steam token push's result. No case carries the token. */
export type SteamTokenPushResult =
    | { readonly type: "held"; readonly steamId: string; readonly expiresAtMs: number }
    | { readonly type: "wrongAccount"; readonly tokenSteamId: string; readonly linkedSteamId: string | null }
    | { readonly type: "invalid"; readonly reason: string };

/** One tracked deal of {@link TrackerState.trackedDeals}. */
export interface TrackedDealRef {
    readonly dealId: string;
    readonly steamOfferId: string | null;
    readonly transactionId: string | null;
}

/** What the tracker holds right now, without either secret. */
export interface TrackerState {
    readonly hasTradingApiKey: boolean;
    readonly steamTokenSteamId: string | null;
    readonly steamTokenExpiresAtMs: number | null;
    readonly linkedSteamId: string | null;
    readonly readySinceMs: number | null;
    readonly trackedDealIds: readonly string[];
    /**
     * The same deals with what tells one attempt of a deal from another: the Steam offer bound to it (`null` before one
     * is) and its deal record (`null` from a backend that does not send it). A deal id is reused when a buyer buys the
     * same offer again.
     */
    readonly trackedDeals: readonly TrackedDealRef[];
    readonly clockOffsetMs: number | null;
    readonly clockSkewed: boolean;
    readonly steamNotLinked: boolean;
    readonly updateRequired: boolean;
    readonly updateDueTimeMs: number | null;
    /** Each tracked deal's deadline, by deal id. */
    readonly dealDeadlines: Readonly<Record<string, number>>;
    /**
     * Whether the last attempt through the Steam proxy pushed with the token failed. While it is, nothing reaches
     * Steam — nothing falls back to a direct connection — and no create or cancel is sent or reported failed. Cleared
     * when a connection gets through it, or another proxy (or none) is pushed. The proxy itself is never readable back.
     */
    readonly steamProxyUnreachable: boolean;
    /** Since when, while `steamProxyUnreachable`. */
    readonly steamProxyUnreachableSinceMs: number | null;
    /** Whether a Steam proxy is held with the token: `set` or `none`, never which one. */
    readonly steamProxy: "set" | "none";
    /**
     * Whether no Steam traffic may go direct: `requireSteamProxy`, or a proxy held once (the tracker is pinned). With
     * `steamProxy: "none"` nothing reaches Steam until a token is pushed with a proxy.
     */
    readonly steamProxyRequired: boolean;
    /** The tracker's `accountLabel`; `"default"` when the host set none. */
    readonly accountLabel: string;
    /** When the current cycle started (the tracker's `nowMs`); `null` between cycles. A cycle that never returns keeps it set. */
    readonly cycleStartedAtMs: number | null;
    /** When the last cycle ended, finished or threw; `null` before the first. */
    readonly lastCycleEndedAtMs: number | null;
    /**
     * When the driver's next cycle is due, from `start` on (the first cycle's `start` time plus `startDelayMs`
     * included); `null` before `start`. After `stop`, `trackerState` throws "tracker stopped".
     */
    readonly nextCycleDueAtMs: number | null;
    /** This tracker's requests in the pool, as `proverPoolState` shows them; empty without a pool. */
    readonly proofs: readonly ProofRequestState[];
}

/** The options of a Steam token push. */
export interface SteamTokenPushOptions {
    /**
     * The HTTP proxy this Steam account's traffic goes through, `http://user:pass@host:port` (HTTP CONNECT; no
     * SOCKS), held with the token. Absent (or `undefined`): a renewal, the proxy held before stays — a push that names
     * none never moves the account back to this host's address. A URL: that proxy from now on, replacing the one held.
     * `null`: no proxy from now on, Steam reached directly — only while none has ever been held (else rejected coded
     * `steamProxyLockedCode()`) and without `requireSteamProxy` (else `steamProxyRequiredCode()`). A token that is not
     * held changes neither. Write-only.
     */
    proxy?: string | null;
}

/**
 * Why a prover process ended before its proof did. `proxy_pinned`: cut because the account's first Steam proxy was
 * pushed mid-proof; the proof runs again through it. `cancelled`: its tracker was stopped, or its pool closed.
 */
export type KillCause = "out_of_memory" | "connect_deadline" | "session_deadline" | "exited" | "proxy_pinned" | "cancelled";

/** Why a proof produced nothing. Every text in it, `summary` included, is redacted. */
export type ProofFailure =
    | { readonly type: "upgrade_refused"; readonly status: number; readonly summary: string }
    | { readonly type: "session_closed"; readonly code: number; readonly reason: string | null; readonly summary: string }
    | { readonly type: "notary_unreachable"; readonly detail: string; readonly summary: string }
    | { readonly type: "version_mismatch"; readonly detail: string; readonly summary: string }
    | { readonly type: "steam_failed"; readonly status: number | null; readonly detail: string; readonly summary: string }
    | { readonly type: "proxy_unreachable"; readonly detail: string; readonly summary: string }
    | { readonly type: "limits_exceeded"; readonly detail: string; readonly summary: string }
    | { readonly type: "prover_killed"; readonly cause: KillCause; readonly detail: string | null; readonly summary: string }
    | { readonly type: "not_started"; readonly reason: string; readonly summary: string }
    | { readonly type: "other"; readonly detail: string; readonly summary: string };

/** How a proof ended: `failure` is `null` for a proof made. */
export interface ProofOutcome {
    readonly dealId: string;
    readonly failure: ProofFailure | null;
}

/**
 * Builds the process's one prover pool. Spawns nothing until a proof is granted a slot. Throws on an unknown option or a
 * value out of range (naming the option, never the value), and "prover files not found" when the child script or the
 * prover's files are missing.
 */
export declare function createProverPool(options: ProverPoolOptions): ProverPoolHandle;

/** Kills every prover process at once, fails every queued request as `cancelled`; later calls with the handle are refused. */
export declare function closeProverPool(pool: ProverPoolHandle): Promise<void>;

/** What the pool holds right now. Throws "unknown prover pool" for a closed pool. */
export declare function proverPoolState(pool: ProverPoolHandle): ProverPoolState;

/**
 * The process's edge rate guard, handed to every tracker as `rateGuard`. It counts the 429 answers of every tracker's
 * DMarket requests in a sliding 10 s window; above 20 it holds every tracker's requests until the longest `Retry-After`
 * seen, and after that only as many as the window leaves room for go out. It keeps `answers + inFlight <= 40` at every
 * moment: a request in flight may still come back 429, so the window can never exceed 40. With no 429 in the window,
 * 40 requests may be in flight; each 429 in the window takes one place until it leaves the window.
 */
export declare function createRateGuard(): RateGuardHandle;

/** What the guard holds right now. */
export declare function rateGuardState(guard: RateGuardHandle): RateGuardState;

/**
 * Builds a tracker for one process and one Steam account. Nothing runs until `start`. Throws on an unknown option
 * or a value of the wrong type, naming the option and never the value; passing `prover` throws "prover moved to
 * createProverPool"; a closed or foreign `proverPool`, an `accountLabel` outside its pattern or held by an open tracker
 * of the same pool, a `notaryUrl` other than the pool's, a negative `startDelayMs` and a `rateGuard` that is not a guard
 * handle are refused by their names.
 */
export declare function createHeadlessTracker(options: HeadlessTrackerOptions): TrackerHandle;

/**
 * Starts the driver: the first cycle after the start delay, then one per wake the loop asks for. No cycle runs
 * before this call, whatever is pushed: a push before it only marks the first cycle due, and a push after it never
 * runs a cycle ahead of the first-cycle slot. A second call does nothing.
 *
 * `options.startDelayMs` replaces the create option and is counted from this call. Throws on an unknown option or a
 * `startDelayMs` that is not a non-negative whole number, naming the option.
 */
export declare function start(handle: TrackerHandle, options?: { startDelayMs?: number }): void;

/**
 * Runs one cycle for the host's explicit call; the SDK never calls it. Called before `start`, it is the one way to run
 * a cycle before start: one cycle now, behind the cycle in flight. Called after `start`, it waits for the
 * first-cycle slot, then runs behind the cycle in flight.
 */
export declare function cycle(handle: TrackerHandle): Promise<void>;

/**
 * Stops the tracker. Its proofs in the pool are cancelled in the same call: the running one's prover process is killed
 * and its slot freed for the next deal due, its queued requests are dropped (`ProofCancelled` each, and a running proof
 * reports `prover_killed` with cause `cancelled`); then every cycle, wake and Steam tunnel is cancelled. The journal on
 * disk stays. Resolves when the slot is free. Every later call with the handle is refused.
 */
export declare function stop(handle: TrackerHandle): Promise<void>;

/**
 * Switches Steam writes (create and cancel offers) of a running tracker on or off; the next directive uses the new
 * value, with no restart. Heartbeat, reads and proofs are unchanged. A stopped tracker is left as it is.
 */
export declare function setSteamWrites(handle: TrackerHandle, enabled: boolean): void;

/** What DMarket says of a Trading API key. No case carries the secret key. */
export type TradingApiKeyCheck =
    | { readonly type: "ok"; readonly dmarketAccountId: string; readonly linkedSteamId: string | null }
    | { readonly type: "refused"; readonly reason: string }
    | { readonly type: "unreachable" }
    | { readonly type: "clockSkew" };

/** Options of `checkTradingApiKey`. */
export interface CheckTradingApiKeyOptions {
    /** The DMarket gateway; `defaultBaseUrl()` by default. */
    readonly baseUrl?: string;
    /** The process's rate guard: the check waits like every DMarket request under it. */
    readonly rateGuard?: RateGuardHandle;
}

/** Options of `pushTradingApiKey`. */
export interface TradingApiKeyPushOptions {
    /** The key was checked through `checkTradingApiKey` already: it is held without a second DMarket check. */
    readonly checked?: { readonly dmarketAccountId: string };
}

/**
 * Checks a Trading API key pair (hex) with DMarket, signed with the key itself, and holds nothing. `refused`: DMarket
 * refused the key: a `401`, or another `4xx` with DMarket's JSON error body (its reason, never the key);
 * `unreachable`: a network error or timeout, a `5xx` (Cloudflare `52x` included), a `429`, or a non-JSON `4xx` from the
 * edge; `clockSkew`: a `401` whose response `Date` is more than 120 s off this host's clock. `linkedSteamId` is `null`
 * when the key's account links no Steam account. Never rejects for a DMarket answer; rejects only on a malformed key, with an `Error`
 * naming the rule and never the value.
 */
export declare function checkTradingApiKey(
    publicKey: string,
    secretKey: string,
    options?: CheckTradingApiKeyOptions,
): Promise<TradingApiKeyCheck>;

/**
 * Pushes the DMarket Trading API key pair (hex). With `options.checked`, the key the host checked through
 * `checkTradingApiKey` is held without a second DMarket check, and the first key is reported `REPLACED`; its
 * `dmarketAccountId` is validated as a string and compared with nothing. Without it, unchanged from 1.x. Throws on an unknown
 * option, naming it.
 */
export declare function pushTradingApiKey(
    handle: TrackerHandle,
    publicKey: string,
    secretKey: string,
    options?: TradingApiKeyPushOptions,
): Promise<TradingApiKeyPushResult>;

/**
 * Pushes a Steam access token, and what becomes of the proxy its Steam traffic goes through (`options.proxy`: kept
 * when absent, replaced by a URL, dropped by `null`). Every Steam call and
 * every proof's Steam leg then tunnels through that proxy and fails rather than go direct: a failure is reported as
 * the `SteamProxyUnreachable` event (`SteamProxyRecovered` ends it), `steamProxyUnreachable` in the state, a create
 * or a cancel deferred (`SteamWriteDeferred`) with `reasons().steamProxyUnreachable` — never sent, read or reported
 * failed — and a proof's `proxy_unreachable`. Rejects a `proxy` that is neither `null` nor an `http://` URL with a host
 * and a port with an `Error` whose `code` is `steamProxyInvalidCode()`, naming the rule and never the value; resolves
 * `invalid` where the host cannot route Steam through a proxy.
 *
 * The proxy is optional, but sticky once set: from the first push held with one, `proxy: null` rejects with an `Error`
 * coded `steamProxyLockedCode()`; with `requireSteamProxy`, a push that would leave none held rejects coded
 * `steamProxyRequiredCode()`. Either way nothing changed, and the caller asked for something refused (a 400).
 */
export declare function pushSteamToken(
    handle: TrackerHandle,
    accessToken: string,
    options?: SteamTokenPushOptions,
): Promise<SteamTokenPushResult>;

/**
 * Replaces the Steam proxy of a tracker that holds a token, keeping the held token: the same rules as
 * `pushSteamToken`'s `options.proxy` (a URL replaces; `null` drops). Rejects coded `steamProxyInvalidCode()`,
 * `steamProxyLockedCode()` or `steamProxyRequiredCode()`; resolves `invalid` where the host cannot route Steam through
 * a proxy, and `{type: "invalid", reason: "no Steam token held"}` (changing nothing) with no token held.
 */
export declare function pushSteamProxy(handle: TrackerHandle, proxy: string | null): Promise<SteamTokenPushResult>;

/** What the tracker holds right now. */
export declare function trackerState(handle: TrackerHandle): TrackerState;

/** The `reason` texts of the events that say why a write or a proof did not run. The same frozen object each call. */
export declare function reasons(): Readonly<{
    offerWritesDisabled: "refused: offer writes are disabled on this client";
    steamSessionMissing: "not run: no usable Steam session on this client";
    tokenExpiringDefer: "the Steam token expires before a create could be confirmed";
    proofTokenExpiring: "the Steam token is too close to its expiry to start a proof";
    noProver: "no notary prover is configured on this host";
    steamProxyUnreachable: "not sent: the Steam proxy could not be reached";
    steamProxyMissing: "no Steam proxy is held, and this tracker requires one";
}>;

/** The `kind` of a failed-cancel check, by name. The same frozen object each call. */
export declare function failedCancelKinds(): Readonly<{
    alreadyInactive: "already_inactive";
    alreadyTraded: "already_traded";
    stillOpen: "still_open";
    unread: "unread";
}>;

/** The `kind` of a directive, by name. The same frozen object each call. */
export declare function directiveActions(): Readonly<{
    createOffer: "create_offer";
    cancelOffer: "cancel_offer";
    reportInventory: "report_inventory";
    unknown: "unknown";
}>;

/** The gateway's error code for a heartbeat refused because the DMarket account links no Steam account. */
export declare function steamNotLinkedCode(): "P2P_STEAM_NOT_LINKED";

/**
 * The `code` of the `Error` `pushSteamToken` rejects with when `options.proxy` is neither `null` nor an `http://` URL
 * with a host and a port. Its message names the rule broken, never the value. No other rejection carries it.
 */
export declare function steamProxyInvalidCode(): "STEAM_PROXY_INVALID";

/**
 * The `code` of the `Error` `pushSteamToken` rejects with for `proxy: null` once a proxy has been held: the tracker is
 * pinned to a proxy; another may replace it, none may not. Nothing changed.
 */
export declare function steamProxyLockedCode(): "STEAM_PROXY_LOCKED";

/**
 * The `code` of the `Error` `pushSteamToken` rejects with, on a tracker made with `requireSteamProxy`, for a push that
 * would leave no proxy held: none named with none held, or `proxy: null`. Nothing changed.
 */
export declare function steamProxyRequiredCode(): "STEAM_PROXY_REQUIRED";

/** Under this much token life no create or proof starts. */
export declare function minWriteTokenLifetimeMs(): number;

/** How far this host's clock may be off DMarket's before `clockSkewed` is set: 120 000 ms, two minutes. */
export declare function maxClockSkewMs(): number;

/** The production notary: `notaryUrl`'s default. */
export declare function defaultNotaryUrl(): string;

/** The production DMarket gateway: `baseUrl`'s default. */
export declare function defaultBaseUrl(): string;

/** The version of the library inside this package: the one the tracker reports on every heartbeat. */
export declare function headlessVersion(): string;

/** The entry of a prover process; the package's `prover-child.mjs` calls it. A host never does. */
export declare function runProverChild(): void;
