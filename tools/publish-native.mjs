#!/usr/bin/env node
// Publish a versioned Creator Android export and its verified resource manifest.
// This tool never requests the bundle URL or runs the exported JavaScript.
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { lstatSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, realpathSync, renameSync,
  rmSync, writeFileSync } from 'node:fs';
import { basename, dirname, isAbsolute, join, relative, resolve, sep } from 'node:path';
import { fileURLToPath } from 'node:url';
import { Script } from 'node:vm';

const MiB = 1024 * 1024;
const identifier = /^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$/;
const resource = /\.(json|bin|cconb|ccon|png|jpg|jpeg|webp|bmp|gif|tga|pvr|pkm|astc|ktx2?|hdr|mp3|ogg|wav|m4a|aac|flac|mp4|webm|mov|ttf|otf|woff2?|fnt|txt|xml|plist|atlas|skel|tmx|csv|bytes|mesh|gltf|glb)$/i;
const sha256 = bytes => createHash('sha256').update(bytes).digest('hex');
const json = bytes => JSON.parse(bytes.toString('utf8').replace(/^\uFEFF/, ''));

function read(path, limit) {
  const stat = lstatSync(path);
  assert(stat.isFile() && stat.nlink === 1, 'Expected a regular file without links: ' + path);
  assert(stat.size > 0 && stat.size <= limit, 'Invalid size: ' + path);
  return readFileSync(path);
}

function descriptor(path) {
  const { gameId, engineVersion, bundleName, bundleUrl, version, entryScene, orientation } = json(read(path, 8 * MiB));
  for (const value of [gameId, bundleName, version, entryScene]) {
    assert(typeof value === 'string' && identifier.test(value), 'Invalid game identifier, scene or version');
  }
  assert(!['main', 'internal', 'resources', 'start-scene'].includes(bundleName), 'Reserved bundle name');
  assert(['3.8.7', '3.8.8'].includes(engineVersion), 'Unsupported Creator export');
  assert(['portrait', 'landscape'].includes(orientation), 'Invalid orientation');
  const url = new URL(bundleUrl);
  assert(typeof bundleUrl === 'string' && bundleUrl.length <= 4096 &&
    /^https?:\/\/[A-Za-z0-9.-]+(?::\d+)?(?:\/[A-Za-z0-9_.-]+)*\/?$/.test(bundleUrl) &&
    url.port !== '0' && !/\/\.\.?(\/|$)/.test(bundleUrl), 'Invalid bundle URL');
  return { gameId, engineVersion, bundleName, bundleUrl, version, entryScene, orientation };
}

function checkConfig(config, game, files) {
  assert(config.name === game.bundleName && config.hasPreloadScript === true &&
    (config.encrypted === undefined || config.encrypted === false) &&
    config.importBase === 'import' && config.nativeBase === 'native', 'Expected a scripted Android bundle');
  assert((config.deps ?? []).every(name => ['main', 'internal', 'resources'].includes(name)), 'External dependency');
  assert(config.extensionMap && typeof config.extensionMap === 'object' && !Array.isArray(config.extensionMap) &&
    Object.keys(config.extensionMap).every(key => key.lastIndexOf('.') === 0 && resource.test(key)),
    'Unsupported extension map');
  const matches = Object.keys(config.scenes).filter(key => key.endsWith('/' + game.entryScene + '.scene'));
  assert.equal(matches.length, 1, 'Missing or ambiguous entry scene');
  const ref = config.scenes[matches[0]];
  const { uuids } = config;
  assert(Array.isArray(uuids) && (config.debug === false
    ? Number.isInteger(ref) && typeof uuids[ref] === 'string'
    : typeof ref === 'string' && uuids.includes(ref)), 'Invalid scene reference');
  // Release exports compress UUIDs and reference them by index. Some scenes share an import pack.
  const id = value => (Number.isInteger(value) ? uuids[value] : value).replace(/^([0-9a-f]{2})([A-Za-z0-9+/]{20})(?=@|$)/i,
    (_, prefix, encoded) => {
      const hex = prefix + Buffer.from(encoded, 'base64').toString('hex');
      return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-');
    });
  const packs = Object.entries(config.packs ?? {}).filter(([, refs]) => refs.some(value => id(value) === id(ref)));
  const keys = packs.length ? packs.map(([key]) => key) : [id(ref)];
  const versions = config.versions?.import ?? [];
  const hashes = new Map();
  for (let i = 0; i < versions.length; i += 2) {
    const hash = versions[i + 1];
    assert(typeof hash === 'string' && /^[A-Za-z0-9_-]{0,64}$/.test(hash), 'Invalid import version');
    hashes.set(id(versions[i]), hash);
  }
  assert(keys.some(key => {
    const stem = 'import/' + key.slice(0, 2) + '/' + key + (hashes.get(key) ? '.' + hashes.get(key) : '');
    return files.some(file => ['.json', '.bin', '.cconb'].some(ext => file.path === stem + ext));
  }), 'Missing scene data or incorrect import version');
}

function inside(directory, path) {
  const rel = relative(directory, path);
  return rel !== '..' && !rel.startsWith('..' + sep) && !isAbsolute(rel);
}

function physicalDestination(path) {
  const stat = lstatSync(path, { throwIfNoEntry: false });
  if (stat) {
    assert(stat.isDirectory(), 'Invalid output directory or link');
    return realpathSync(path);
  }
  assert(dirname(path) !== path, 'Missing output drive');
  return join(physicalDestination(dirname(path)), basename(path));
}

function verifyExisting(directory, expected, prefix = '') {
  for (const name of readdirSync(directory)) {
    const file = join(directory, name);
    const path = prefix + name;
    if (lstatSync(file).isDirectory()) {
      verifyExisting(file, expected, path + '/');
    } else {
      assert(expected.get(path) === sha256(read(file, 128 * MiB)), 'Existing content differs, change version: ' + path);
      expected.delete(path);
    }
  }
}

function publish(root, destination, game, files) {
  const inventory = { ...game, files };
  const descriptor = Buffer.from(JSON.stringify(game, null, 2) + '\n');
  const manifest = Buffer.from(JSON.stringify(inventory, null, 2) + '\n');
  assert(manifest.length <= 8 * MiB, 'Manifest too large');
  const main = 'game-' + game.gameId + '.json';
  const companion = game.bundleName + '.' + game.version + '.files.json';
  const exists = lstatSync(destination, { throwIfNoEntry: false });
  if (exists && readdirSync(destination).length) {
    // An existing output is immutable, even if only its script or metadata changed.
    const expected = new Map(files.map(file => ['bundle/' + file.path, file.sha256]));
    expected.set(main, sha256(descriptor));
    expected.set(companion, sha256(manifest));
    verifyExisting(destination, expected);
    assert.equal(expected.size, 0, 'Incomplete existing release, choose a new directory');
    return inventory;
  }
  mkdirSync(dirname(destination), { recursive: true });
  const stage = mkdtempSync(join(dirname(destination), '.native-release-'));
  try {
    for (const file of files) {
      const data = read(join(root, file.path), file.size);
      assert.equal(sha256(data), file.sha256, 'Source changed during publication: ' + file.path);
      const target = join(stage, 'bundle', file.path);
      mkdirSync(dirname(target), { recursive: true });
      writeFileSync(target, data, { flag: 'wx' });
    }
    writeFileSync(join(stage, companion), manifest, { flag: 'wx' });
    writeFileSync(join(stage, main), descriptor, { flag: 'wx' });
    if (exists) {
      // Windows cannot rename a directory over an existing empty directory. Write the public entry last.
      for (const name of ['bundle', companion, main]) renameSync(join(stage, name), join(destination, name));
    } else renameSync(stage, destination);
  } finally {
    rmSync(stage, { recursive: true, force: true });
  }
  return inventory;
}

export function publishNative(gamePath, input, output) {
  const game = descriptor(gamePath);
  assert(lstatSync(input).isDirectory() && basename(input) === game.bundleName, 'Invalid export directory');
  const root = realpathSync(input);
  const destination = physicalDestination(resolve(output));
  assert(!inside(root, destination) && !inside(destination, root), 'Overlapping directories');
  const scriptName = 'index.' + game.version + '.js';
  const configName = 'cc.config.' + game.version + '.json';
  const script = read(join(root, scriptName), 32 * MiB);
  const source = script.toString('utf8');
  new Script(source, { filename: scriptName }); // Parse only.
  assert(source.includes('System.register(') && source.includes('virtual:///prerequisite-imports/' + game.bundleName) &&
    source.includes('bundle://' + game.bundleName + '/'), 'Unexpected bundle script');
  let total = script.length;
  const files = [{ path: scriptName, size: script.length, sha256: sha256(script) }];
  let config;
  function visit(prefix) {
    for (const name of readdirSync(join(root, prefix)).sort()) {
      const path = prefix + name;
      if (path === scriptName) continue;
      assert(path.length <= 512 && !/[\\:?#%\x00-\x1f\x7f]|[. ]$/.test(name) &&
        Buffer.byteLength(name) <= 255, 'Unsupported path: ' + path);
      const file = join(root, path);
      if (lstatSync(file).isDirectory()) {
        assert(prefix || name === 'import' || name === 'native', 'Unsupported directory: ' + path);
        visit(path + '/');
        continue;
      }
      assert(prefix ? resource.test(name) : path === configName, 'Unexpected file: ' + path);
      const bytes = read(file, path === configName ? 8 * MiB : 128 * MiB);
      if (path === configName) config = json(bytes);
      total += bytes.length;
      assert(files.length < 10000 && total <= 512 * MiB, 'Bundle exceeds size or count limit');
      files.push({ path, size: bytes.length, sha256: sha256(bytes) });
    }
  }
  visit('');
  assert(config, 'Missing ' + configName);
  checkConfig(config, game, files);
  return publish(root, destination, game, files);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  assert(process.argv.length === 5, 'Usage: node tools/publish-native.mjs <input-game.json> <trusted-export-dir> <output-dir>');
  const result = publishNative(...process.argv.slice(2));
  console.log('game-' + result.gameId + '.json', result.bundleName, result.version, result.files.length, 'files');
}
