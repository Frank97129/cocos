import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { existsSync, linkSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, symlinkSync,
  truncateSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { publishNative } from './publish-native.mjs';

function fixture(t) {
  const root = mkdtempSync(fileURLToPath(new URL('./.native-test-', import.meta.url)));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const source = join(root, 'unit');
  const out = join(root, 'release');
  const descriptor = join(root, 'game.json');
  const config = { name: 'unit', scenes: { 'db://assets/unit/Start.scene': 0 }, uuids: ['ab123'],
    debug: false, importBase: 'import', nativeBase: 'native', extensionMap: {}, hasPreloadScript: true,
    versions: { import: [0, 'da5'] } };
  const game = { gameId: '2048', bundleName: 'unit', version: '7518e', engineVersion: '3.8.8',
    entryScene: 'Start', orientation: 'portrait', bundleUrl: 'http://example.org:20001' };
  const js = 'System.register("virtual:///prerequisite-imports/unit", ["bundle://unit/_virtual/unit"]);';
  const write = (name, bytes) => writeFileSync(join(source, name), bytes);
  mkdirSync(join(source, 'import', 'ab'), { recursive: true });
  write('cc.config.7518e.json', JSON.stringify(config));
  write('index.7518e.js', js);
  write('import/ab/ab123.da5.json', '[]');
  const run = (changes, destination = out) => {
    writeFileSync(descriptor, JSON.stringify({ ...game, ...changes }));
    return publishNative(descriptor, source, destination);
  };
  return { root, source, out, run, config, game, js, write };
}

test('publishes seven fields, a companion inventory and an exact export without running the script', t => {
  const { source, out, run, game, js, write } = fixture(t);
  const digest = data => createHash('sha256').update(data).digest('hex');
  write('index.7518e.js', js + '\nthrow new Error("must not run");');
  mkdirSync(join(source, 'native'));
  write('native/icon.png', Buffer.from([0x89, 0x50, 0x4e, 0x47]));
  const { files, ...fields } = run({ token: 'ignored', files: [], scriptSha256: 'stale' });
  assert.deepEqual(fields, game);
  assert.deepEqual(files.map(file => file.path), [
    'index.7518e.js', 'cc.config.7518e.json', 'import/ab/ab123.da5.json', 'native/icon.png'
  ]);
  for (const file of files) {
    const bytes = readFileSync(join(source, file.path));
    assert.deepEqual(file, { path: file.path, size: bytes.length, sha256: digest(bytes) });
    assert.deepEqual(readFileSync(join(out, 'bundle', file.path)), bytes);
  }
  assert.deepEqual(readdirSync(out).sort(), ['bundle', 'game-2048.json', 'unit.7518e.files.json']);
  assert.deepEqual(JSON.parse(readFileSync(join(out, 'game-2048.json'))), game);
  const manifest = readFileSync(join(out, 'unit.7518e.files.json'));
  assert.deepEqual(JSON.parse(manifest), { ...game, files });
  assert.deepEqual(run(), { ...game, files });
});

test('an existing release rejects changed metadata, script, assets and tampered files', t => {
  const { out, run, js, write } = fixture(t);
  mkdirSync(out);
  run();
  const manifest = join(out, 'game-2048.json');
  const original = readFileSync(manifest);
  assert.throws(() => run({ orientation: 'landscape' }), /change version/);
  write('index.7518e.js', js + '\n');
  assert.throws(() => run(), /change version/);
  write('index.7518e.js', js);
  write('import/ab/ab123.da5.json', '[1]');
  assert.throws(() => run(), /change version/);
  write('import/ab/ab123.da5.json', '[]');
  writeFileSync(join(out, 'bundle', 'index.7518e.js'), 'tampered');
  assert.throws(() => run(), /change version/);
  assert.deepEqual(readFileSync(manifest), original);
});

test('rejects mismatched export metadata, unsafe paths and scripts in remote resources', t => {
  const { out, run, config, write } = fixture(t);
  for (const bad of [{ version: '../test' }, { bundleName: 'main' }, { gameId: 2048 },
    { engineVersion: '3.7.0' }, { entryScene: 'Missing' }, { bundleUrl: 'file:///etc' },
    { bundleUrl: 'https://example.org/path/../other' }, { orientation: 'bad' }]) {
    assert.throws(() => run(bad));
  }
  for (const bad of [{ versions: { import: [0, 'old'] } }, { versions: { import: [0, 'da5', 0] } },
    { importBase: '../other' }, { name: 'wrong' },
    { hasPreloadScript: false }, { encrypted: true }, { deps: ['other'] }, { extensionMap: { '.js': [] } }]) {
    write('cc.config.7518e.json', JSON.stringify({ ...config, ...bad }));
    assert.throws(() => run());
  }
  write('cc.config.7518e.json', JSON.stringify(config));
  write('import/ab/other.JSC', 'forbidden');
  assert.throws(() => run(), /Unexpected file/);
  assert(!existsSync(out));
});

test('only the matching, syntactically valid index up to 32 MiB is allowed', t => {
  const { source, out, run, js, write } = fixture(t);
  write('index.7518e.js', 'System.register("other");');
  assert.throws(() => run(), /Unexpected bundle script/);
  write('index.7518e.js', js + '(');
  assert.throws(() => run(), SyntaxError);
  truncateSync(join(source, 'index.7518e.js'), 32 * 1024 * 1024 + 1);
  assert.throws(() => run(), /Invalid size/);
  write('index.7518e.js', js);
  write('import/ab/other.js', js);
  assert.throws(() => run(), /Unexpected file/);
  write('index.old.js', js);
  assert.throws(() => run(), /Unexpected file/);
  assert(!existsSync(out));
});

test('input and release directories cannot contain each other', t => {
  const { root, source, run } = fixture(t);
  for (const path of [root, source, join(source, 'sub', 'release')]) {
    assert.throws(() => run({}, path), /Overlapping/);
  }
  assert(!existsSync(join(source, 'sub')));
});

test('rejects hard-linked resources', t => {
  const { root, source, run } = fixture(t);
  writeFileSync(join(root, 'asset.json'), '[]');
  try {
    linkSync(join(root, 'asset.json'), join(source, 'import', 'ab', 'other.json'));
  } catch (error) {
    if (error.code === 'EPERM') return t.skip('This process cannot create a hard link');
    throw error;
  }
  assert.throws(() => run(), /links/);
});

test('linked directories cannot add outside resources or redirect the output', t => {
  const { root, source, run } = fixture(t);
  const external = join(root, 'external');
  mkdirSync(external);
  writeFileSync(join(external, 'asset.json'), '[]');
  try {
    symlinkSync(external, join(root, 'linked'), 'junction');
  } catch (error) {
    if (error.code === 'EPERM') return t.skip('This process cannot create a directory link');
    throw error;
  }
  assert.throws(() => run({}, join(root, 'linked')), /Invalid output directory/);
  symlinkSync(external, join(source, 'native'), 'junction');
  assert.throws(() => run(), /Unexpected file|links/);
  assert.deepEqual(readdirSync(external), ['asset.json']);
});
