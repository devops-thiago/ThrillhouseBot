// The part of github.com and api.github.com the upgrade test needs, so the dashboard can be signed
// in to and answers from the stored rows. It runs in a container that answers to both names on the
// test's own network: the bot under test keeps its default addresses and never reaches GitHub.
//
// usage: node fake-github.mjs <keystore.p12>, with its password in KEYSTORE_PASSWORD

import { randomBytes } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { createServer } from 'node:https';

const LOGIN = 'upgrade-user';
const INSTALLATION = 424242;
const REPOSITORY = 737373;

const token = `fake-${randomBytes(16).toString('hex')}`;
const account = { login: LOGIN, id: 1, type: 'User' };
const installation = { id: INSTALLATION, account, suspended_at: null };
const repository = { id: REPOSITORY, name: 'app', full_name: `${LOGIN}/app`, private: false, owner: account };

// The test ends well inside the hour the installation token is good for.
const expiresAt = new Date(Date.now() + 3_600_000).toISOString();

const answers = new Map([
  ['POST /login/oauth/access_token', { access_token: token, token_type: 'bearer', scope: 'read:user' }],
  ['GET /user', { ...account, name: 'Upgrade User', avatar_url: 'https://github.com/upgrade-user.png' }],
  ['GET /user/installations', { total_count: 1, installations: [installation] }],
  [`GET /user/installations/${INSTALLATION}/repositories`, { total_count: 1, repositories: [repository] }],
  ['GET /app', { id: 1, slug: 'thrillhousebot', owner: account }],
  [`GET /app/installations/${INSTALLATION}`, installation],
  [`POST /app/installations/${INSTALLATION}/access_tokens`, { token, expires_at: expiresAt }],
]);

createServer({ pfx: readFileSync(process.argv[2]), passphrase: process.env.KEYSTORE_PASSWORD }, (request, response) => {
  const path = request.url.split('?')[0];
  const answer = answers.get(`${request.method} ${path}`);
  console.log(`${request.method} ${path} -> ${answer ? 200 : 404}`);
  request.resume();
  response.writeHead(answer ? 200 : 404, { 'content-type': 'application/json' });
  response.end(JSON.stringify(answer ?? { message: 'Not Found' }));
}).listen(443, () => console.log('ready'));

process.on('SIGTERM', () => process.exit(0));
