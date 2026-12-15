import { test } from 'node:test';
import assert from 'node:assert/strict';
import { once } from 'node:events';
import { createHash } from 'node:crypto';
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { publish, serve } from './publish.mjs';

function fixture(t) {
  const root = mkdtempSync(fileURLToPath(new URL('./.test-', import.meta.url)));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const remote = join(root, 'remote');
  const out = join(root, 'dist');
  const bundle = join(remote, 'unit');
  const config = { name: 'unit', scenes: { 'db://assets/unit/Start.scene': 0 }, uuids: ['ab123'],
    debug: false, importBase: 'import', nativeBase: 'native', extensionMap: {} };
  const write = (name, data) => writeFileSync(join(bundle, name), data);
  mkdirSync(join(bundle, 'import', 'ab'), { recursive: true });
  write('import/ab/ab123.json', '[]');
  write('cc.config.json', JSON.stringify(config));
  return { root, out, bundle, config, write, run: opts => publish({ remote, out, version: '1.0', ...opts }) };
}

test('native directory is preserved and the loopback server exposes only catalog files', async t => {
  const { run, out, bundle, write } = fixture(t);
  mkdirSync(join(bundle, 'native'));
  write('native/音 频.bin', 'bytes');
  const result = await run();
  const { games: [game] } = JSON.parse(readFileSync(join(out, 'games.json'), 'utf8'));
  assert.equal(game.scene, 'Start');
  assert.equal(game.bundleUrl, 'http://127.0.0.1:8787/1.0/unit');
  assert.equal(game.md5Version, '');
  assert.deepEqual(JSON.parse(readFileSync(join(out, 'game-unit.json'), 'utf8')), game);
  assert.deepEqual(game.files.find(file => file.path.startsWith('native/')), {
    path: 'native/音 频.bin', size: 5, sha256: createHash('sha256').update('bytes').digest('hex'),
  });
  const server = serve(result).listen(0, '127.0.0.1');
  t.after(() => server.close());
  await once(server, 'listening');
  const base = 'http://127.0.0.1:' + server.address().port;
  assert.deepEqual(await (await fetch(base + '/game-unit.json')).json(), game);
  assert.equal(await (await fetch(base + '/1.0/unit/native/音 频.bin')).text(), 'bytes');
  assert.equal((await fetch(base + '/%2e%2e%2fremote/unit/cc.config.json')).status, 404);
});

test('one manifest per game exposes no other entries from a shared release', async t => {
  const { run, bundle, config, out } = fixture(t);
  const sibling = join(bundle, '..', 'second');
  mkdirSync(join(sibling, 'import', 'ab'), { recursive: true });
  writeFileSync(join(sibling, 'cc.config.json'), JSON.stringify({ ...config, name: 'second' }));
  writeFileSync(join(sibling, 'import', 'ab', 'ab123.json'), '[]');
  const { games } = await run({ baseUrl: 'https://cdn.example.com/games' });
  assert.equal(games.length, 2);
  for (const game of games) {
    const single = JSON.parse(readFileSync(join(out, 'game-' + game.id + '.json'), 'utf8'));
    assert.deepEqual(single, game);
    assert.equal(single.bundleUrl, 'https://cdn.example.com/games/1.0/' + game.id);
    assert.equal(single.games, undefined);
  }
});

test('versioned merged packs accept a selected scene and CDN prefix', async t => {
  const { run, write, config, bundle } = fixture(t);
  config.scenes['db://assets/unit/Menu.scene'] = 1;
  config.uuids.push('ab345');
  config.packs = { ab456: [0, 1] };
  config.versions = { import: ['ab456', '9a9b'] };
  rmSync(join(bundle, 'cc.config.json'));
  write('cc.config.0f0e.json', JSON.stringify(config));
  await assert.rejects(run(), /多个场景/);
  const opts = { scenes: { unit: 'Menu' }, baseUrl: 'https://cdn.example.com/base/' };
  await assert.rejects(run(opts), /缺失/);
  write('import/ab/ab456.9a9b.json', '[]');
  const { games: [game] } = await run(opts);
  assert.equal(game.scene, 'Menu');
  assert.equal(game.md5Version, '0f0e');
  assert.equal(game.bundleUrl, 'https://cdn.example.com/base/1.0/unit');
});

test('invalid updates and mutable releases never replace the catalog', async t => {
  const { run, write, out, config } = fixture(t);
  await run();
  const original = readFileSync(join(out, 'games.json'));
  const single = readFileSync(join(out, 'game-unit.json'));
  write('import/ab/ab123.json', '[1]');
  await assert.rejects(run(), /更换/);
  write('cc.config.json', JSON.stringify({ ...config, hasPreloadScript: true }));
  await assert.rejects(run({ version: '2' }), /脚本/);
  write('import/ab/code.JSC', 'forbidden');
  await assert.rejects(run({ version: '2' }), /可执行/);
  assert.deepEqual(readFileSync(join(out, 'games.json')), original);
  assert.deepEqual(readFileSync(join(out, 'game-unit.json')), single);
});

test('rejects directory overlap, traversal and non-local cleartext origins', async t => {
  const { run, bundle } = fixture(t);
  await assert.rejects(run({ version: '../unsafe' }));
  await assert.rejects(run({ baseUrl: 'http://example.com' }));
  await assert.rejects(run({ out: bundle }), /重叠/);
  await assert.rejects(run({ scenes: { unit: '../Start' } }), /路径/);
});

test('rejects inconsistent native configurations and disguised script extensions', async t => {
  const { run, write, config } = fixture(t);
  for (const change of [{ importBase: undefined }, { deps: ['external'] }, { extensionMap: { '.js': [] } },
    { uuids: [] }, { name: 'main' }, { hasPreloadScript: 1 }]) {
    write('cc.config.json', JSON.stringify({ ...config, ...change }));
    await assert.rejects(run());
  }
  write('cc.config.json', JSON.stringify(config));
  write('import/ab/download.MJS', 'x');
  await assert.rejects(run(), /可执行/);
});
