import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { createServer } from 'node:http';
import { test } from 'node:test';
import { request } from './request.mjs';

/** Serves `handler` on a free port while `use` runs with its address. */
async function serving(handler, use) {
  const server = createServer(handler);
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  try {
    await use(`http://127.0.0.1:${server.address().port}`);
  } finally {
    server.closeAllConnections();
    server.close();
  }
}

test('an answer comes back with its status, headers and body', () =>
  serving((_, response) => response.writeHead(503, { 'x-from': 'bot' }).end('starting'), async (address) => {
    const { status, headers, body } = await request(`${address}/q/health/ready`);
    assert.deepEqual([status, headers.get('x-from'), body], [503, 'bot', 'starting']);
  }));

test('a server that never answers is given up on', () =>
  serving(() => {}, (address) =>
    assert.rejects(request(`${address}/q/health/ready?a=b`, {}, 50), /^Error: GET \/q\/health\/ready had no answer in 50 ms$/)));

test('an answer that stops halfway is given up on', () =>
  serving((_, response) => response.writeHead(200).write('{"status":'), (address) =>
    assert.rejects(request(address, { method: 'POST' }, 50), /POST \/ had no answer in 50 ms/)));

test('a fetch that stays pending with nothing else to wait for does not end the process', () => {
  const script = `
    globalThis.fetch = () => new Promise(() => {});
    const { request } = await import(${JSON.stringify(new URL('./request.mjs', import.meta.url).href)});
    await request('http://bot/', {}, 50).catch((error) => console.log(error.message));`;
  const { status, stdout } = spawnSync(process.execPath, ['--input-type=module', '-e', script], { encoding: 'utf8' });
  assert.deepEqual([status, stdout.trim()], [0, 'GET / had no answer in 50 ms']);
});
