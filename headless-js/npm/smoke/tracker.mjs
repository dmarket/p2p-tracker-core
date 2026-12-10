// A tracker on a prover pool, from the installed package: the child script and the prover's files are found from the
// package itself, and a directory without them is refused when the pool is built.
import * as headless from '@dmarket/p2p-tracker-headless';
import assert from 'node:assert/strict';
import { mkdtempSync } from 'node:fs';
import os from 'node:os';
import path from 'node:path';

setTimeout(() => {
  console.error('tracker: the process did not end after stop');
  process.exit(1);
}, 20_000).unref();

const temp = (name) => mkdtempSync(path.join(os.tmpdir(), `headless-smoke-${name}-`));

const pool = headless.createProverPool({ size: 2 });
assert.equal(headless.proverPoolState(pool).size, 2);
const tracker = headless.createHeadlessTracker({ dataDir: temp('data'), proverPool: pool, accountLabel: 'smoke' });
const state = headless.trackerState(tracker);
assert.equal(state.hasTradingApiKey, false);
assert.deepEqual(state.trackedDealIds, []);
assert.deepEqual(state.dealDeadlines, {});
await headless.stop(tracker);
headless.setSteamWrites(tracker, false);
await headless.closeProverPool(pool);
assert.throws(() => headless.proverPoolState(pool), /unknown prover pool/);
assert.throws(() => headless.createHeadlessTracker({ dataDir: temp('data'), prover: {} }), /prover moved to createProverPool/);

assert.throws(() => headless.createProverPool({ assetsDir: temp('empty') }), /prover files not found/);

console.log('tracker: ok (default prover files found; an empty assetsDir refused)');
