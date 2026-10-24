#!/usr/bin/env node
/**
 * v1.22.5 (audit R4) — pre-deploy rules versioning gate.
 *
 * Firestore rules changes are the one deploy that can lock phones out of
 * their own data, yet the deployed rules carried no trace of WHICH source
 * revision produced them. This gate fixes that in two places:
 *
 *   1. The rules-tests CI job runs this script on every push that touches
 *      firestore-rules/** — a rules file without a RULES_VERSION marker
 *      fails the job, so an untraceable rules change can never even reach
 *      the deploy workflow.
 *   2. The deploy-firebase job runs it right before `firebase deploy` and
 *      stamps the extracted version + source commit + timestamp into the
 *      deployed file as a footer comment, so the version visible in the
 *      Firebase console always names the exact revision that is live.
 *
 * Usage:  node check_rules_version.mjs [rules-file]
 * Prints: the RULES_VERSION id (exit 0), or an error (exit 1).
 */

import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';

const file = process.argv[2]
  || fileURLToPath(new URL('./firestore.rules', import.meta.url));

let src;
try {
  src = readFileSync(file, 'utf8');
} catch (e) {
  console.error(`FAIL: cannot read ${file}: ${e.message}`);
  process.exit(1);
}

const m = src.match(/^\/\/\s*RULES_VERSION:\s*(\S+)/m);
if (!m) {
  console.error(`FAIL: ${file} has no RULES_VERSION marker.`);
  console.error('Add a line of the form   // RULES_VERSION: <id>   near the');
  console.error('top of the rules file (see the v1.22.5 audit R4 note there).');
  process.exit(1);
}

console.log(m[1]);
