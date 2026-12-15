#!/usr/bin/env node
// Publish Creator 3.8.7 native Asset Bundles. Requires Node.js 20+; no npm install.
import { createHash } from 'node:crypto';
import {
  copyFileSync, createReadStream, existsSync, lstatSync, mkdirSync, mkdtempSync,
  readFileSync, readdirSync, realpathSync, renameSync, rmSync, writeFileSync,
} from 'node:fs';
import { createServer } from 'node:http';
import { basename, isAbsolute, join, relative, resolve, sep } from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';

const local = 'http://127.0.0.1:8787';
const defaultOut = fileURLToPath(new URL('../dist', import.meta.url));
const MiB = 1024 * 1024;
const identifier = /^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$/;
const releaseVersion = /^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$/;
const configFile = /^cc\.config(?:\.([A-Za-z0-9_-]{1,64}))?\.json$/;
const resource = /\.(json|bin|cconb|ccon|png|jpg|jpeg|webp|bmp|gif|tga|pvr|pkm|astc|ktx2?|hdr|mp3|ogg|wav|m4a|aac|flac|mp4|webm|mov|ttf|otf|woff2?|fnt|txt|xml|plist|atlas|skel|tmx|csv|bytes|mesh|gltf|glb)$/i;

function requireValid(valid, message) {
  if (!valid) throw new Error(message);
}

function baseAddress(value) {
  const url = new URL(value);
  requireValid(url.protocol === 'https:' || (url.protocol === 'http:' && url.hostname === '127.0.0.1'),
    'CDN 地址需要 HTTPS，本机调试可用 ' + local);
  requireValid(!url.username && !url.password && !url.search && !url.hash, '资源根地址不能包含用户信息、参数或片段');
  requireValid(!/%(?:2f|5c|2e|00)|\/\//i.test(url.pathname), '资源根地址路径不规范');
  return url.href.replace(/\/+$/, '');
}

function isInside(root, path) {
  const rel = relative(root, path);
  return rel !== '..' && !rel.startsWith('..' + sep) && !isAbsolute(rel);
}

function directory(path) {
  requireValid(lstatSync(path).isDirectory(), '请使用真实目录，不能是符号链接或文件 ' + path);
  return realpathSync(path);
}

function checkPath(path) {
  requireValid(path.length <= 512 && !/[\\:?#%\x00-\x1f\x7f]/.test(path)
    && path.split('/').every(part => part && Buffer.byteLength(part) <= 255 && !/[. ]$/.test(part)),
    '资源路径不可用 ' + path);
}

async function sha256(path) {
  const hash = createHash('sha256');
  for await (const chunk of createReadStream(path)) hash.update(chunk);
  return hash.digest('hex');
}

// Hash the precise bytes to be published, including the unmodified native configuration.
async function inventory(root, destination) {
  const files = [];
  let bytes = 0;
  async function visit(prefix) {
    for (const name of readdirSync(join(root, prefix)).sort()) {
      const path = prefix + name;
      checkPath(path);
      const source = join(root, path);
      const info = lstatSync(source);
      if (info.isDirectory()) {
        requireValid(prefix || name === 'import' || name === 'native', '不支持的目录 ' + path);
        await visit(path + '/');
        continue;
      }
      requireValid(info.isFile() && info.nlink === 1, '不允许链接或非常规文件 ' + source);
      requireValid(prefix ? resource.test(name) : configFile.test(name), '意外文件或可执行内容 ' + path);
      bytes += info.size;
      requireValid(files.length < 10000 && info.size > 0 && info.size <= 128 * MiB && bytes <= 512 * MiB,
        '文件为空或超出资源包大小、数量限制 ' + source);
      const target = destination ? join(destination, path) : source;
      if (destination) {
        mkdirSync(join(destination, prefix), { recursive: true });
        copyFileSync(source, target);
        requireValid(lstatSync(target).size === info.size, '复制时资源发生变化，请重新发布 ' + source);
      }
      files.push({ path, size: info.size, sha256: await sha256(target) });
    }
  }
  await visit('');
  return files;
}

// Release builds refer to the uuids array by index and may compress a UUID to 22 characters.
function assetId(uuids, ref) {
  const value = uuids[ref] ?? ref;
  requireValid(typeof value === 'string' && value.length > 0, 'cc.config 的资源索引无效 ' + ref);
  return value.replace(/^([0-9a-fA-F]{2})([A-Za-z0-9+/]{20})(?=@|$)/, (_, prefix, encoded) => {
    const hex = prefix + Buffer.from(encoded, 'base64').toString('hex');
    return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-');
  });
}

function entryScene(config, files, selection) {
  const scenes = Object.keys(config.scenes ?? {});
  requireValid(scenes.length > 0, '缺少入口场景，请将 .scene 置于 Asset Bundle 内');
  const scene = selection?.replace(/\.scene$/, '') ?? (scenes.length === 1 ? basename(scenes[0], '.scene') : '');
  requireValid(scene?.trim() && !scene.startsWith('/') && !scene.endsWith('/'),
    '多个场景时请指定 --scene ' + config.name + '=入口场景名');
  checkPath(scene);
  const matches = scenes.filter(key => key.endsWith('/' + scene + '.scene'));
  requireValid(matches.length === 1, '入口场景不存在或不唯一 ' + scene);
  const ref = config.scenes[matches[0]];
  requireValid(config.debug === false ? Number.isInteger(ref) && typeof config.uuids[ref] === 'string'
    : typeof ref === 'string' && config.uuids.includes(ref), '入口场景索引无效');
  const id = ref => assetId(config.uuids, ref);
  const uuid = id(config.scenes[matches[0]]);
  // Merge All / Merge JSON can store a scene under a pack ID rather than the scene UUID.
  const packs = Object.entries(config.packs ?? {}).filter(([, refs]) => refs.some(ref => id(ref) === uuid));
  const candidates = packs.length ? packs.map(([key]) => key) : [uuid];
  const hashes = new Map();
  const versions = config.versions?.import ?? [];
  for (let i = 0; i < versions.length; i += 2) hashes.set(id(versions[i]), versions[i + 1]);
  requireValid(candidates.some(key => {
    const suffix = hashes.get(key) ? '.' + hashes.get(key) : '';
    const stem = 'import/' + key.slice(0, 2) + '/' + key + suffix;
    return files.some(file => ['.json', '.bin', '.cconb'].some(ext => file.path === stem + ext));
  }), '入口场景的 import 资源缺失或版本不匹配 ' + scene);
  return scene;
}

async function prepare(input, stage, title, scene) {
  const id = basename(input);
  requireValid(identifier.test(id) && !['main', 'internal', 'resources', 'start-scene'].includes(id),
    '无效或保留的包名 ' + id);
  const target = join(stage, id);
  const files = await inventory(directory(input), target);
  const configs = files.filter(file => configFile.test(file.path));
  requireValid(configs.length === 1, '需要一个原生 cc.config[.hash].json，请检查 Android 构建目录');
  requireValid(configs[0].size <= 8 * MiB, '配置文件超过 8 MiB');
  const path = configs[0].path;
  const config = JSON.parse(readFileSync(join(target, path), 'utf8').replace(/^\uFEFF/, ''));
  requireValid(config.name === id, 'cc.config.name 必须与目录名一致');
  requireValid(config.hasPreloadScript === undefined || config.hasPreloadScript === false,
    '禁止远端脚本，请将游戏组件预置在启动器中');
  requireValid(config.importBase === 'import' && config.nativeBase === 'native',
    '仅支持默认 import 和 native 目录');
  requireValid(Array.isArray(config.uuids) && config.extensionMap && typeof config.extensionMap === 'object'
    && !Array.isArray(config.extensionMap) && Object.keys(config.extensionMap).every(ext =>
      ext.startsWith('.') && ext.lastIndexOf('.') === 0 && resource.test(ext)), '资源索引或扩展名无效');
  requireValid(config.deps === undefined || (Array.isArray(config.deps)
    && config.deps.every(dep => ['main', 'internal', 'resources'].includes(dep))),
    '存在未内置的外部 Bundle 依赖，请将依赖放入本包');
  return { id, title: title ?? id, scene: entryScene(config, files, scene),
    md5Version: configFile.exec(path)[1] ?? '', engineVersion: '3.8.7', files };
}

export async function publish({ remote, version, out = defaultOut, baseUrl = local, scenes = {}, titles = {} }) {
  requireValid(remote && typeof version === 'string' && releaseVersion.test(version) && !version.endsWith('.'),
    '请提供 --remote 目录和 --version 版本号');
  const base = baseAddress(baseUrl);
  const root = directory(resolve(remote));
  mkdirSync(out, { recursive: true });
  const destination = directory(out);
  requireValid(!isInside(root, destination) && !isInside(destination, root), '输入和输出目录不能重叠');
  const names = readdirSync(root).sort();
  requireValid(names.length && names.length <= 100, '每次发布需要 1 至 100 个资源包');
  for (const id of [...Object.keys(scenes), ...Object.keys(titles)]) {
    requireValid(names.includes(id), '未找到指定的包 ' + id);
  }
  // Commit the catalog only after all resources are valid. A failed update leaves the last catalog intact.
  const staging = mkdtempSync(join(destination, '.publish-'));
  const stage = join(staging, version);
  const games = [];
  try {
    for (const id of names) {
      try {
        const game = await prepare(join(root, id), stage, Object.hasOwn(titles, id) ? titles[id] : undefined,
          Object.hasOwn(scenes, id) ? scenes[id] : undefined);
        games.push({ ...game, bundleUrl: [base, version, id].join('/'), version });
      } catch (err) {
        throw new Error(id + ' → ' + err.message, { cause: err });
      }
    }
    const catalog = JSON.stringify({ games }) + '\n';
    requireValid(Buffer.byteLength(catalog) <= 8 * MiB, 'games.json 超过 8 MiB');
    requireValid(!/^(games|game-[\w-]+)\.json$/i.test(version), '版本号不能与清单文件名重复');
    for (const game of games) {
      writeFileSync(join(staging, 'game-' + game.id + '.json'), JSON.stringify(game) + '\n', { flag: 'wx' });
    }
    const release = join(destination, version);
    if (existsSync(release)) {
      const existing = directory(release);
      for (const game of games) {
        const old = join(existing, game.id);
        requireValid(existsSync(old) && JSON.stringify(await inventory(directory(old))) === JSON.stringify(game.files),
          '此版本已发布，资源变更后请更换 --version');
      }
    } else {
      renameSync(stage, release);
    }
    writeFileSync(join(staging, 'games.json'), catalog, { flag: 'wx' });
    for (const game of games) {
      const name = 'game-' + game.id + '.json';
      renameSync(join(staging, name), join(destination, name));
    }
    renameSync(join(staging, 'games.json'), join(destination, 'games.json'));
    return { games, destination, base };
  } finally {
    rmSync(staging, { recursive: true, force: true });
  }
}

export function serve({ games, destination, base }) {
  const url = new URL(base);
  requireValid(url.origin === local && url.pathname === '/', '--serve 仅支持 ' + local);
  const allowed = new Set(['/games.json']);
  for (const game of games) {
    allowed.add('/game-' + game.id + '.json');
    for (const file of game.files) allowed.add('/' + game.version + '/' + game.id + '/' + file.path);
  }
  return createServer((request, response) => {
    let path;
    try { path = decodeURIComponent(request.url.split('?')[0]); } catch { /* invalid URL */ }
    if (!allowed.has(path) || !['GET', 'HEAD'].includes(request.method)) {
      response.writeHead(404).end();
      return;
    }
    response.setHeader('Content-Type', path.endsWith('.json') ? 'application/json' : 'application/octet-stream');
    response.setHeader('Cache-Control', 'no-store');
    const stream = createReadStream(join(destination, path));
    stream.on('error', () => response.headersSent ? response.destroy() : response.writeHead(404).end());
    stream.pipe(response);
  });
}

function overrides(entries) {
  const values = Object.create(null);
  for (const entry of entries ?? []) {
    const split = entry.indexOf('=');
    const key = entry.slice(0, split);
    const value = entry.slice(split + 1).trim();
    requireValid(split > 0 && value && !Object.hasOwn(values, key), '请按 包名=值 传参，不能重复 ' + entry);
    values[key] = value;
  }
  return values;
}

async function main() {
  const { values } = parseArgs({ options: {
    remote: { type: 'string' }, version: { type: 'string' }, out: { type: 'string' },
    'base-url': { type: 'string', default: local }, serve: { type: 'boolean' },
    scene: { type: 'string', multiple: true }, title: { type: 'string', multiple: true },
    help: { type: 'boolean', short: 'h' },
  } });
  if (values.help) {
    console.log('node tools/publish.mjs --remote <Android 的 remote 目录> --version <版本号>\n'
      + '  [--scene 包名=入口场景名] [--title 包名=显示名称] [--out 输出目录]\n'
      + '  [--base-url HTTPS资源根地址 | --serve]\n'
      + '默认发布到项目的 dist 目录。多场景包须指定 --scene，多个包的参数可重复指定。');
    return;
  }
  const baseUrl = baseAddress(values['base-url']);
  requireValid(!values.serve || baseUrl === local, '本机调试时请勿指定 CDN 根地址');
  const result = await publish({ ...values, baseUrl, scenes: overrides(values.scene), titles: overrides(values.title) });
  console.log('已发布 ' + result.games.length + ' 个包至 ' + result.destination);
  if (values.serve) {
    const server = serve(result);
    server.on('error', err => { console.error(err.message); process.exitCode = 1; });
    server.listen(8787, '127.0.0.1', () => console.log(local + '/games.json\nadb reverse tcp:8787 tcp:8787'));
  }
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch(err => { console.error(err.message); process.exitCode = 1; });
}
