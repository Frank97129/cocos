import { test } from 'node:test';
import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import { readFileSync } from 'node:fs';
import { runInNewContext } from 'node:vm';

const cache = '/data/user/0/unit/files/cocos-sdk/v1/';
const directory = cache + 'a'.repeat(64) + '/';
const first = { scriptBundle: 'game_2048', md5Version: '7518e', bundleUrl: directory + 'game_2048' };
const second = { scriptBundle: 'game_puzzle', md5Version: 'b45f9', bundleUrl: cache + 'b'.repeat(64) + '/game_puzzle' };
const firstScript = first.bundleUrl + '/index.7518e.js';
const secondScript = second.bundleUrl + '/index.b45f9.js';
const script = readFileSync(new URL('../creator/build/android/data/assets/main/index.js', import.meta.url), 'utf8');
const tick = () => new Promise(resolve => setImmediate(resolve));
const finish = async () => { await tick(); await tick(); };

test('exported launcher reads the splash flag before game.init and preserves Creator defaults', async () => {
  const launcher = readFileSync(new URL('../creator/build/android/data/application.js', import.meta.url), 'utf8');
  for (const flag of [false, true, undefined]) {
    const events = [];
    let Application;
    const System = { register(_, factory) {
      factory((name, value) => {
        if (name === 'Application') Application = value;
        return value;
      }).execute();
    } };
    runInNewContext(launcher, { System, console: { warn() {} } });
    const app = new Application();
    app.init({
      DebugMode: { INFO: 1, ERROR: 2 },
      native: { reflection: { callStaticMethod(...args) {
        events.push(args);
        if (flag === undefined) throw new Error('bridge unavailable');
        return flag;
      } } },
      game: {
        async init({ settingsPath, overrideSettings }) {
          events.push(settingsPath, overrideSettings.splashScreen?.totalTime);
        },
        run() { events.push('run'); },
      },
    });
    await app.start();
    assert.deepEqual(events, [
      ['com/cocos/lib/EngineOptions', 'showSplashScreen', '()Z'],
      'src/settings.json', flag === false ? 0 : undefined, 'run',
    ]);
  }
});

function launch({ config = {}, failImport = false, design = { width: 720, height: 1280 }, areas = [] } = {}) {
  let currentScene;
  const atActivation = [];
  const paramsAtActivation = [];
  const messages = [];
  const bundles = new Map([['internal', {}]]);
  const released = [];
  const scripts = [];
  const imports = [];
  const installed = new Set([firstScript, secondScript]);
  const sceneLoads = [];
  const resolutions = [];
  const api = {};
  const bridge = { sendToNative(event, data) { messages.push([event, JSON.parse(data)]); } };
  const cc = {
    cclegacy: { _RF: { push() {}, pop() {} } },
    _decorator: { ccclass: () => type => type }, Component: class {}, EventTarget: EventEmitter, game: new EventEmitter(),
    SafeArea: class {}, Widget: { AlignMode: { ON_WINDOW_RESIZE: 'resize' } },
    ResolutionPolicy: { SHOW_ALL: 'all', FIXED_WIDTH: 'width', FIXED_HEIGHT: 'height' },
    view: {
      getDesignResolutionSize: () => {
        const [width, height] = resolutions.at(-1) ?? [960, 640];
        return { width, height };
      },
      getResolutionPolicy: () => 'default',
      setDesignResolutionSize: (...args) => resolutions.push(args),
    },
    assetManager: {
      getBundle: name => bundles.get(name),
      removeBundle: bundle => bundles.delete(bundle.name),
    },
    AssetManager: { Bundle: class {
      init(config) { Object.assign(this, config); bundles.set(this.name, this); }
      releaseAll() { released.push(this.name); }
      getSceneInfo(scene) { return scene === 'Start'; }
      loadScene(scene, progress, complete) {
        sceneLoads.push({ name: this.name, progress, complete });
        progress(1, 2);
        const contentSize = { clone: () => ({ ...design }) };
        const node = { getComponent: () => ({ contentSize }) };
        setImmediate(() => complete(null, { scene: {
          getComponentInChildren: () => ({ node }),
          getComponentsInChildren(type) { assert.equal(type, cc.SafeArea); return areas; },
        } }));
      }
    } },
    director: {
      addPersistRootNode() {}, removePersistRootNode() {},
      getScene: () => currentScene,
      runScene(scene, before, done) {
        before();
        currentScene = scene.scene;
        atActivation.push(areas.map(area => area.symmetric));
        paramsAtActivation.push(api.getGameLoadParams());
        done(null, scene);
      },
    },
    native: { bridge, fileUtils: {
      getWritablePath: () => '/data/user/0/unit/files/',
      isFileExist: path => /\/cc\.config\.(abc|7518e|b45f9)\.json$/.test(path) || installed.has(path),
      getStringFromFile(path) {
        const name = path.split('/').at(-2);
        return JSON.stringify({ name, uuids: [], scenes: {}, extensionMap: {}, deps: ['internal'],
          hasPreloadScript: ['bad', 'game_2048', 'game_puzzle'].includes(name),
          importBase: 'import', nativeBase: 'native', ...config });
      },
    } },
  };
  const System = { async import(id) {
    imports.push(id);
    if (failImport) throw new Error('import failed');
  }, register(id, deps, define) {
    if (!id.endsWith('/Bootstrap.ts')) return;
    const module = define((key, value) => {
      if (typeof key === 'string') api[key] = value;
      else Object.assign(api, key);
      return value;
    });
    module.setters[0](cc);
    module.execute();
  } };
  runInNewContext(script, { System, console, require: path => scripts.push(path) });
  const loader = new api.Bootstrap();
  loader.onLoad();
  const open = (requestId, payload) => bridge.onNative(requestId === 1 ? 'OPEN_GAME' : 'SWITCH_GAME',
    JSON.stringify({ requestId, scene: 'Start', engineVersion: '3.8.7', ...payload }));
  const request = (requestId, name) => open(requestId, { md5Version: 'abc', bundleUrl: directory + name });
  return { bridge, api, messages, request, released, loader, cc, scripts, imports, open, installed, sceneLoads, resolutions, atActivation, paramsAtActivation };
}

test('two games use only their installed scripts, reuse registered modules and switch exit handlers', async () => {
  const { open, messages, released, loader, cc, scripts, imports, resolutions } = launch();
  open(1, { ...first, scriptUrl: 'https://example.org/untrusted.js', scriptPath: '../untrusted.js' });
  await finish();
  assert.deepEqual(messages.at(-1), ['GAME_READY', { requestId: 1 }]);
  assert.deepEqual(scripts, [firstScript]);
  assert.deepEqual(resolutions, [[720, 1280, 'all']]);
  const bundle = cc.assetManager.getBundle('game_2048');
  assert.equal(bundle.base, directory + 'game_2048/');
  assert.equal(bundle.hasPreloadScript, false);
  cc.game.emit('game_2048:exit');
  assert.deepEqual(messages.at(-1), ['CLOSE_GAME', { requestId: 1 }]);
  open(2, second);
  await finish();
  cc.game.emit('game_2048:exit');
  assert.deepEqual(messages.at(-1), ['GAME_READY', { requestId: 2 }]);
  cc.game.emit('game_puzzle:exit');
  assert.deepEqual(messages.at(-1), ['CLOSE_GAME', { requestId: 2 }]);
  assert.deepEqual(resolutions.slice(1), [[960, 640, 'default'], [720, 1280, 'all']]);
  open(3, first);
  await finish();
  assert.deepEqual(messages.at(-1), ['GAME_READY', { requestId: 3 }]);
  cc.game.emit('game_2048:exit');
  assert.deepEqual(messages.at(-1), ['CLOSE_GAME', { requestId: 3 }]);
  assert.deepEqual(scripts, [firstScript, secondScript]);
  assert.deepEqual(imports, ['virtual:///prerequisite-imports/game_2048', 'virtual:///prerequisite-imports/game_puzzle']);
  loader.onDestroy();
  assert.equal(cc.game.listenerCount('game_2048:exit'), 0);
  assert.equal(cc.game.listenerCount('game_puzzle:exit'), 0);
  assert.deepEqual(released, ['game_2048', 'game_puzzle', 'game_2048']);
});

test('invalid bridge values, mismatched configs and missing files cannot trigger a script', async () => {
  for (const override of [
    { bundleUrl: 'https://example.org/game_2048' },
    { bundleUrl: 'file://' + first.bundleUrl },
    { bundleUrl: directory + '../game_2048' },
    { bundleUrl: directory + 'game_2048/index.7518e.js' },
    { bundleUrl: '/sdcard/game_2048' },
    { scriptBundle: '../game_2048' }, { scriptBundle: second.scriptBundle },
    { scriptBundle: undefined }, { scriptBundle: null },
    { md5Version: '../7518e' }, { md5Version: '' }, { md5Version: ['7518e'] },
    { md5Version: 'b45f9' }, { scene: 'Unknown' }, { engineVersion: 'other' },
  ]) {
    const { open, messages, scripts, imports, loader } = launch();
    open(1, { ...first, ...override });
    await finish();
    assert.equal(messages.at(-1)[0], 'GAME_ERROR', JSON.stringify(override));
    assert.deepEqual(scripts, []);
    assert.deepEqual(imports, []);
    loader.onDestroy();
  }
  for (const config of [
    { name: 'other' }, { hasPreloadScript: false }, { hasPreloadScript: 'true' }, { encrypted: true },
    { importBase: '../import' }, { deps: ['outside'] }, { scenes: [] }, { extensionMap: 'invalid' },
  ]) {
    const { open, messages, scripts, loader } = launch({ config });
    open(1, first);
    await finish();
    assert.equal(messages.at(-1)[0], 'GAME_ERROR', JSON.stringify(config));
    assert.deepEqual(scripts, []);
    loader.onDestroy();
  }
  const { open, messages, installed, scripts, released, loader } = launch();
  installed.delete(firstScript);
  installed.add('assets/game_2048/index.7518e.js');
  open(1, first);
  await finish();
  assert.equal(messages.at(-1)[0], 'GAME_ERROR');
  assert.deepEqual(scripts, []);
  assert.deepEqual(released, ['game_2048']);
  loader.onDestroy();
});

test('switch during import or scene loading suppresses stale events and late callbacks', async () => {
  const { open, messages, loader, sceneLoads, scripts, released } = launch();
  open(1, first);
  open(2, second);
  await tick();
  assert.deepEqual(sceneLoads.map(load => load.name), ['game_puzzle']);
  open(3, first);
  await finish();
  assert.deepEqual(messages.filter(([event]) => event === 'GAME_READY'), [['GAME_READY', { requestId: 3 }]]);
  assert.deepEqual(scripts, [firstScript, secondScript]);
  assert.deepEqual(released, ['game_2048', 'game_puzzle']);
  const count = messages.length;
  sceneLoads[0].progress(9, 10);
  sceneLoads[0].complete(new Error('late error'));
  await tick();
  assert.equal(messages.length, count);
  loader.onDestroy();
});

test('import failure or shutdown before import completes never starts the scene', async () => {
  for (const failImport of [true, false]) {
    const { open, loader, messages, sceneLoads, released } = launch({ failImport });
    open(1, first);
    if (!failImport) loader.onDestroy();
    const count = messages.length;
    await finish();
    if (failImport) assert.equal(messages.at(-1)[0], 'GAME_ERROR');
    else assert.equal(messages.length, count);
    assert.deepEqual(sceneLoads, []);
    assert.deepEqual(released, ['game_2048']);
    if (failImport) loader.onDestroy();
  }
});

test('a second install of a previously unloaded game cannot replace live SystemJS registrations', async () => {
  const { open, request, loader, scripts, messages, installed, resolutions } = launch();
  open(1, first);
  await finish();
  request(2, 'unit');
  await finish();
  assert.deepEqual(resolutions.at(-1), [960, 640, 'default']);
  const replacement = cache + 'c'.repeat(64) + '/game_2048';
  installed.add(replacement + '/index.b45f9.js');
  open(3, { ...first, bundleUrl: replacement, md5Version: 'b45f9' });
  await finish();
  assert.equal(messages.at(-1)[0], 'GAME_ERROR');
  assert.deepEqual(scripts, [firstScript]);
  loader.onDestroy();
});

test('built Bootstrap mounts resources, relays events and releases old bundles', async () => {
  const { bridge, api, messages, request, released, loader } = launch();
  assert.deepEqual(messages, [['READY', {}]]);
  request(1, 'unit');
  await tick();
  assert.deepEqual(messages.at(-1), ['GAME_READY', { requestId: 1 }]);
  let value;
  api.hostEvents.on('HOST_EVENT', payload => { value = payload.name; });
  bridge.onNative('HOST_EVENT', '{"name":"in"}');
  assert.equal(value, 'in');
  api.sendGameEvent('out', 7);
  assert.deepEqual(messages.at(-1), ['GAME_EVENT', { name: 'out', data: 7, requestId: 1 }]);
  request(2, 'next');
  await tick();
  assert.deepEqual(released, ['unit']);
  api.closeGame();
  assert.deepEqual(messages.at(-1), ['CLOSE_GAME', { requestId: 2 }]);
  loader.onDestroy();
  assert.deepEqual(released, ['unit', 'next']);
});

test('room content uses independent edges before activation and refreshes without resizing the surface', async () => {
  const updates = [];
  const invalidated = [];
  const widgets = ['resize', 'once', 'always', 'disabled'].map(mode => ({
    alignMode: mode === 'disabled' ? 'resize' : mode, enabledInHierarchy: mode !== 'disabled',
    node: {}, setDirty() { invalidated.push(mode); },
  }));
  const areas = [true, false].map(enabledInHierarchy => ({
    enabledInHierarchy, symmetric: true, updateArea() { updates.push(this.enabledInHierarchy); },
    node: { getComponentsInChildren: () => widgets },
  }));
  const { bridge, cc, api, open, loader, resolutions, atActivation } = launch({ areas });
  open(1, { ...first, roomSafeArea: true });
  await finish();
  assert.deepEqual(atActivation, [[false, false]]);
  assert.deepEqual(resolutions, [[720, 1280, 'width']]);
  const pushed = [];
  const events = [];
  cc.game.on('GAME_VIEW_INFO_CHANGED', info => pushed.push(JSON.stringify(info)));
  api.hostEvents.on('HOST_EVENT', event => events.push(event.name));
  const info = { width: 1080, height: 2400, safeArea: { left: 30, top: 604, right: 42, bottom: 470 } };
  const change = () => bridge.onNative('HOST_EVENT', JSON.stringify({ name: 'GAME_VIEW_INFO_CHANGED', data: info }));
  change();
  assert.deepEqual(pushed, [JSON.stringify(info)]);
  info.safeArea.top = 720;
  change();
  assert.deepEqual(updates, [true, true]);
  assert.deepEqual(invalidated, ['resize', 'resize']);
  assert.deepEqual(events, ['GAME_VIEW_INFO_CHANGED', 'GAME_VIEW_INFO_CHANGED']);
  assert.equal(resolutions.length, 1);
  open(2, second);
  await finish();
  assert.deepEqual(resolutions.slice(1), [[960, 640, 'default'], [720, 1280, 'all']]);
  loader.onDestroy();
  change();
  assert.equal(updates.length, 2);
});

test('first runtime inset update opts into full-room layout for a landscape game', async () => {
  const { bridge, open, loader, resolutions } = launch({ design: { width: 1280, height: 720 } });
  open(1, first);
  await finish();
  assert.deepEqual(resolutions, [[1280, 720, 'all']]);
  bridge.onNative('HOST_EVENT', JSON.stringify({ name: 'GAME_VIEW_INFO_CHANGED',
    data: { width: 1920, height: 1080, safeArea: { left: 26, top: 0, right: 17, bottom: 12 } } }));
  assert.deepEqual(resolutions.at(-1), [1280, 720, 'height']);
  loader.onDestroy();
});

test('launch parameters are ready at scene activation and survive a failed switch', async () => {
  const { open, loader, api, paramsAtActivation, messages } = launch();
  const profile = { roomId: 'room-a', userId: '42', nickname: 'Player', avatar: 'a.png', language: 'zh-CN' };
  assert.equal(api.getGameLoadParams(), null);
  open(1, { ...first, loadParams: profile });
  await finish();
  assert.deepEqual({ ...paramsAtActivation[0] }, profile);
  assert.ok(Object.isFrozen(api.getGameLoadParams()));
  open(2, { ...second, scene: 'Missing', loadParams: { ...profile, userId: 'new' } });
  await finish();
  assert.equal(messages.at(-1)[0], 'GAME_ERROR');
  assert.equal(api.getGameLoadParams().userId, '42');
  open(3, { ...second, loadParams: { ...profile, language: 'pt-BR' } });
  await finish();
  assert.equal(paramsAtActivation[1].language, 'pt-BR');
  open(4, first);
  await finish();
  assert.equal(paramsAtActivation[2], null);
  loader.onDestroy();
});

test('standalone guest launch and later nested updates use immutable snapshots on both event channels', async () => {
  const { open, loader, api, cc, bridge, paramsAtActivation, sceneLoads } = launch();
  const guest = { language: 'zh-CN', extras: {} };
  open(1, { ...first, loadParams: guest });
  await finish();
  assert.equal(JSON.stringify(paramsAtActivation[0]), JSON.stringify(guest));
  assert.ok(Object.isFrozen(paramsAtActivation[0].extras));
  const user = { userId: '42', nickname: 'Player' };
  const extras = { seats: [{ team: 2, status: [true, null, 'ready'] }], roomId: 'extra-only' };
  const joined = { language: 'pt-BR', user, roomId: 'room-a', extras, ...user, avatar: '' };
  let eventParams, hostParams;
  cc.game.on('GAME_LOAD_PARAMS', data => { eventParams = data; });
  api.hostEvents.on('HOST_EVENT', event => { hostParams = event.data; });
  const push = data => bridge.onNative('HOST_EVENT', JSON.stringify({ name: 'GAME_LOAD_PARAMS', data }));
  push(joined);
  assert.equal(eventParams, api.getGameLoadParams());
  assert.equal(eventParams, hostParams);
  assert.equal(JSON.stringify(eventParams), JSON.stringify(joined));
  assert.equal(eventParams.user.userId, eventParams.userId);
  assert.equal(eventParams.roomId, 'room-a');
  assert.equal(eventParams.extras.roomId, 'extra-only');
  const previous = eventParams;
  for (const node of [previous, previous.user, previous.extras, previous.extras.seats,
    previous.extras.seats[0], previous.extras.seats[0].status]) assert.ok(Object.isFrozen(node));
  assert.throws(() => { previous.extras.seats[0].team = 1; }, TypeError);
  assert.throws(() => { previous.user.nickname = 'changed'; }, TypeError);
  assert.equal(Object.isFrozen(user), false);
  assert.equal(Object.isFrozen(extras.seats), false);
  push(guest);
  assert.equal(eventParams, hostParams);
  assert.equal(JSON.stringify(api.getGameLoadParams()), JSON.stringify(guest));
  assert.equal(previous.user.nickname, 'Player');
  assert.equal(sceneLoads.length, 1);
  open(2, { ...second, loadParams: joined });
  await finish();
  assert.ok(Object.isFrozen(paramsAtActivation[1].user));
  assert.ok(Object.isFrozen(paramsAtActivation[1].extras.seats[0].status));
  loader.onDestroy();
});

test('downloaded games get the current language via cc.game and clearing the profile removes it', async () => {
  const { open, loader, bridge, cc, api, sceneLoads } = launch();
  const profile = { roomId: 'r1', userId: 'u1', nickname: '', avatar: '', language: 'ar-SA' };
  open(1, { ...first, loadParams: profile });
  await finish();
  const updates = [];
  const push = data => bridge.onNative('HOST_EVENT', JSON.stringify({ name: 'GAME_LOAD_PARAMS', data }));
  cc.game.on('GAME_LOAD_PARAMS', params => updates.push(params?.language ?? null));
  push(profile);
  push({ ...profile, language: 'en-IN' });
  assert.equal(api.getGameLoadParams().language, 'en-IN');
  assert.equal(sceneLoads.length, 1);
  push(null);
  assert.equal(api.getGameLoadParams(), null);
  push(profile);
  loader.onDestroy();
  assert.equal(api.getGameLoadParams(), null);
  push(profile);
  assert.deepEqual(updates, ['ar-SA', 'en-IN', null, 'ar-SA']);
});

test('host queries keep business ids separate from the current scene generation', async () => {
  const { bridge, api, messages, request, loader } = launch();
  request(1, 'unit');
  await tick();
  request(2, 'next');
  await tick();
  const received = [];
  const onReply = payload => received.push(JSON.stringify(payload));
  api.hostEvents.on('HOST_EVENT', onReply);
  api.sendGameEvent('GET_ROOM_INFO', { requestId: 'room-1' });
  assert.deepEqual(messages.at(-1), ['GAME_EVENT', {
    requestId: 2, name: 'GET_ROOM_INFO', data: { requestId: 'room-1' },
  }]);
  const reply = JSON.stringify({ name: 'GET_ROOM_INFO', data: {
    requestId: 'room-1', ok: true, value: { roomId: 'r1' },
  } });
  bridge.onNative('HOST_EVENT', reply);
  api.hostEvents.off('HOST_EVENT', onReply);
  bridge.onNative('HOST_EVENT', reply);
  assert.deepEqual(received, [reply]);
  loader.onDestroy();
});

test('resource-only mode blocks unexpected scripts, traversal and stale completions', async () => {
  const { messages, request, loader, scripts, imports } = launch();
  request(1, 'bad');
  await tick();
  assert.equal(messages.at(-1)[0], 'GAME_ERROR');
  request(2, '../unsafe');
  await tick();
  assert.equal(messages.at(-1)[0], 'GAME_ERROR');
  request(3, 'unit');
  request(4, 'next');
  await tick();
  await tick();
  assert.deepEqual(messages.filter(([event]) => event === 'GAME_READY'), [['GAME_READY', { requestId: 4 }]]);
  request(5, 'late');
  loader.onDestroy();
  const count = messages.length;
  await tick();
  assert.equal(messages.length, count);
  assert.deepEqual(scripts, []);
  assert.deepEqual(imports, []);
});
