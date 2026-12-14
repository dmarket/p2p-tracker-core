// A host file against the package's types: every name imports, each push result narrows by `type`, and every field
// of the state reads with the type it has at runtime. Type-checked only (`tsc --noEmit`), never run.
import {
    closeProverPool,
    createHeadlessTracker,
    createProverPool,
    createRateGuard,
    cycle,
    defaultBaseUrl,
    defaultNotaryUrl,
    directiveActions,
    failedCancelKinds,
    headlessVersion,
    maxClockSkewMs,
    minWriteTokenLifetimeMs,
    proverPoolState,
    pushSteamToken,
    pushTradingApiKey,
    rateGuardState,
    reasons,
    runProverChild,
    setSteamWrites,
    start,
    steamNotLinkedCode,
    steamProxyInvalidCode,
    steamProxyLockedCode,
    steamProxyRequiredCode,
    stop,
    trackerState,
    type HeadlessTrackerOptions,
    type KeyChange,
    type KillCause,
    type ProofFailure,
    type ProofOutcome,
    type ProverLineStream,
    type ProverPoolHandle,
    type ProverPoolOptions,
    type ProverPoolState,
    type RateGuardHandle,
    type RateGuardState,
    type SteamTokenPushOptions,
    type SteamTokenPushResult,
    type TrackerHandle,
    type TrackedDealRef,
    type TrackerState,
    type TradingApiKeyPushResult,
} from "@dmarket/p2p-tracker-headless";

function describeFailure(failure: ProofFailure): string {
    switch (failure.type) {
        case "upgrade_refused":
            return `${failure.status}`;
        case "session_closed":
            return `${failure.code} ${failure.reason ?? ""}`;
        case "notary_unreachable":
        case "version_mismatch":
        case "limits_exceeded":
        case "proxy_unreachable":
        case "other":
            return failure.detail;
        case "steam_failed":
            return `${failure.status ?? "no status"} ${failure.detail}`;
        case "prover_killed": {
            const cause: KillCause = failure.cause;
            return `${cause} ${failure.detail ?? ""}`;
        }
        case "not_started":
            return failure.reason;
        default: {
            const unhandled: never = failure;
            return unhandled;
        }
    }
}

const poolOptions: ProverPoolOptions = {
    size: 4,
    notaryUrl: defaultNotaryUrl(),
    proofsPerChild: 1,
    threadCount: 4,
    assetsDir: "/opt/prover",
    connectDeadlineMs: 30_000,
    sessionDeadlineMs: 240_000,
    onProverLine: (stream: ProverLineStream, line: string) => {
        const fromHost: boolean = stream === "host";
        void fromHost;
        void line;
    },
    nowMs: () => Date.now(),
};
const pool: ProverPoolHandle = createProverPool(poolOptions);
const guard: RateGuardHandle = createRateGuard();

const options: HeadlessTrackerOptions = {
    dataDir: "/var/lib/tracker",
    baseUrl: defaultBaseUrl(),
    steamWrites: false,
    notaryUrl: defaultNotaryUrl(),
    proverPool: pool,
    accountLabel: "account-1",
    startDelayMs: 1_500,
    rateGuard: guard,
    onEvent: (json: string) => void JSON.parse(json),
    onProofOutcome: (outcome: ProofOutcome) => {
        const dealId: string = outcome.dealId;
        const summary: string = outcome.failure === null ? "proved" : `${outcome.failure.summary} ${describeFailure(outcome.failure)}`;
        void dealId;
        void summary;
    },
    nowMs: () => Date.now(),
    requireSteamProxy: true,
};

// @ts-expect-error the prover moved to the pool
const perTrackerProver: HeadlessTrackerOptions = { dataDir: "/tmp", prover: {} };
void perTrackerProver;
// @ts-expect-error a plain object is not a pool handle
const foreignPool: HeadlessTrackerOptions = { dataDir: "/tmp", proverPool: {} };
void foreignPool;

// @ts-expect-error an option the tracker does not have
const unknownOption: HeadlessTrackerOptions = { dataDir: "/tmp", pollMs: 5 };
// @ts-expect-error dataDir is required
const noDataDir: HeadlessTrackerOptions = {};
void unknownOption;
void noDataDir;

const handle: TrackerHandle = createHeadlessTracker(options);
start(handle);
start(handle, { startDelayMs: 0 });
// @ts-expect-error an option start does not have
start(handle, { delayMs: 0 });
// @ts-expect-error a plain object is not a handle
start({});

async function host(): Promise<void> {
    await cycle(handle);
    setSteamWrites(handle, false);
    // @ts-expect-error the switch takes a flag
    setSteamWrites(handle, "off");

    const poolState: ProverPoolState = proverPoolState(pool);
    const slots: [number, number, number, number] = [poolState.size, poolState.processes, poolState.running, poolState.queued];
    const backoff: number | null = poolState.notaryBackoffUntilMs;
    for (const request of poolState.requests) {
        const place: number | null = request.position;
        const state: "queued" | "proving" | "failing" = request.state;
        void [place, state, request.accountLabel, request.dealId, request.atRisk];
    }
    const guardState: RateGuardState = rateGuardState(guard);
    void [slots, backoff, guardState.answers, guardState.inFlight, guardState.holdUntilMs];
    await closeProverPool(pool);

    const key: TradingApiKeyPushResult = await pushTradingApiKey(handle, "public", "secret");
    switch (key.type) {
        case "held": {
            const change: KeyChange = key.change;
            const publicKey: string = key.publicKey;
            // @ts-expect-error a held key has no reason
            void key.reason;
            void change;
            void publicKey;
            break;
        }
        case "invalid": {
            const reason: string = key.reason;
            // @ts-expect-error an invalid key has no public key
            void key.publicKey;
            void reason;
            break;
        }
        case "accountChanged": {
            const ids: [string, string, string, string | null] = [key.publicKey, key.heldPublicKey, key.linkedSteamId, key.keyLinkedSteamId];
            // @ts-expect-error keyLinkedSteamId may be null
            const keyLinked: string = key.keyLinkedSteamId;
            void ids;
            void keyLinked;
            break;
        }
        case "unverified": {
            const unverified: [string, string] = [key.publicKey, key.reason];
            void unverified;
            break;
        }
        default: {
            const unhandled: never = key;
            void unhandled;
        }
    }
    // @ts-expect-error no push result has this type
    if (key.type === "rejected") void key;

    const token: SteamTokenPushResult = await pushSteamToken(handle, "token");
    switch (token.type) {
        case "held": {
            const held: [string, number] = [token.steamId, token.expiresAtMs];
            // @ts-expect-error a held token has no reason
            void token.reason;
            void held;
            break;
        }
        case "wrongAccount": {
            const ids: [string, string | null] = [token.tokenSteamId, token.linkedSteamId];
            void ids;
            break;
        }
        case "invalid": {
            const reason: string = token.reason;
            // @ts-expect-error an invalid token has no Steam id
            void token.steamId;
            void reason;
            break;
        }
        default: {
            const unhandled: never = token;
            void unhandled;
        }
    }
    // @ts-expect-error no push result has this type
    if (token.type === "expired") void token;
    const proxied: SteamTokenPushOptions = { proxy: "http://user:pass@127.0.0.1:3128" };
    const viaProxy: SteamTokenPushResult = await pushSteamToken(handle, "token", proxied);
    const renewal: SteamTokenPushResult = await pushSteamToken(handle, "token", {});
    const direct: SteamTokenPushResult = await pushSteamToken(handle, "token", { proxy: null });
    void [viaProxy, renewal, direct];
    // @ts-expect-error the proxy is a URL string
    void pushSteamToken(handle, "token", { proxy: 3128 });

    const state: TrackerState = trackerState(handle);
    const hasTradingApiKey: boolean = state.hasTradingApiKey;
    const steamTokenSteamId: string | null = state.steamTokenSteamId;
    const steamTokenExpiresAtMs: number | null = state.steamTokenExpiresAtMs;
    const linkedSteamId: string | null = state.linkedSteamId;
    const readySinceMs: number | null = state.readySinceMs;
    const trackedDealIds: readonly string[] = state.trackedDealIds;
    const trackedDeals: readonly TrackedDealRef[] = state.trackedDeals;
    const firstDeal: TrackedDealRef | undefined = trackedDeals[0];
    const offerOfFirst: string | null | undefined = firstDeal?.steamOfferId;
    const recordOfFirst: string | null | undefined = firstDeal?.transactionId;
    const idOfFirst: string | undefined = firstDeal?.dealId;
    const clockOffsetMs: number | null = state.clockOffsetMs;
    const clockSkewed: boolean = state.clockSkewed;
    const steamNotLinked: boolean = state.steamNotLinked;
    const updateRequired: boolean = state.updateRequired;
    const updateDueTimeMs: number | null = state.updateDueTimeMs;
    const dealDeadlines: Readonly<Record<string, number>> = state.dealDeadlines;
    const steamProxyUnreachable: boolean = state.steamProxyUnreachable;
    const steamProxyUnreachableSinceMs: number | null = state.steamProxyUnreachableSinceMs;
    const steamProxy: "set" | "none" = state.steamProxy;
    const steamProxyRequired: boolean = state.steamProxyRequired;
    // @ts-expect-error the proxy is never readable back
    void state.proxy;
    // @ts-expect-error the state is read-only
    state.clockSkewed = true;
    void [
        hasTradingApiKey,
        steamTokenSteamId,
        steamTokenExpiresAtMs,
        linkedSteamId,
        readySinceMs,
        trackedDealIds,
        trackedDeals,
        offerOfFirst,
        recordOfFirst,
        idOfFirst,
        clockOffsetMs,
        clockSkewed,
        steamNotLinked,
        updateRequired,
        updateDueTimeMs,
        dealDeadlines,
        steamProxyUnreachable,
        steamProxyUnreachableSinceMs,
        steamProxy,
        steamProxyRequired,
    ];

    await stop(handle);
}

const reasonTexts: string[] = Object.values(reasons());
const createOffer: "create_offer" = directiveActions().createOffer;
const alreadyTraded: "already_traded" = failedCancelKinds().alreadyTraded;
const notLinked: "P2P_STEAM_NOT_LINKED" = steamNotLinkedCode();
const proxyInvalid: "STEAM_PROXY_INVALID" = steamProxyInvalidCode();
const proxyLocked: "STEAM_PROXY_LOCKED" = steamProxyLockedCode();
const proxyRequired: "STEAM_PROXY_REQUIRED" = steamProxyRequiredCode();
const proxyMissing: "no Steam proxy is held, and this tracker requires one" = reasons().steamProxyMissing;
// @ts-expect-error the constants are frozen
reasons().noProver = "changed";
const durations: [number, number] = [minWriteTokenLifetimeMs(), maxClockSkewMs()];
const version: string = headlessVersion();
const childEntry: () => void = runProverChild;
void [reasonTexts, createOffer, alreadyTraded, notLinked, proxyInvalid, proxyLocked, proxyRequired, proxyMissing, durations, version, childEntry, host];
