import { test } from 'node:test';
import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import { readFileSync } from 'node:fs';
import { runInNewContext } from 'node:vm';

const directory = '/data/user/0/unit/files/cocos-sdk/v1/' + 'a'.repeat(64) + '/';
const script = readFileSync(new URL('../creator/build/android/data/assets/main/index.js', import.meta.url), 'utf8');
const tick = () => new Promise(resolve => setImmediate(resolve));

function launch() {
  const messages = [];
  const bundles = new Map([['internal', {}]]);
  const released = [];
  const api = {};
  const bridge = { sendToNative(event, data) { messages.push([event, JSON.parse(data)]); } };
  const cc = {
    cclegacy: { _RF: { push() {}, pop() {} } },
    _decorator: { ccclass: () => type => type }, Component: class {}, EventTarget: EventEmitter,
    assetManager: {
      getBundle: name => bundles.get(name),
      removeBundle: bundle => bundles.delete(bundle.name),
    },
    AssetManager: { Bundle: class {
      init(config) { Object.assign(this, config); bundles.set(this.name, this); }
      releaseAll() { released.push(this.name); }
      getSceneInfo(scene) { return scene === 'Start'; }
      loadScene(scene, progress, complete) {
        progress(1, 2);
        setImmediate(() => complete(null, scene));
      }
    } },
    director: {
      addPersistRootNode() {}, removePersistRootNode() {},
      runScene(scene, before, done) { before(); done(null, scene); },
    },
    native: { bridge, fileUtils: {
      getWritablePath: () => '/data/user/0/unit/files/',
      isFileExist: path => path.endsWith('/cc.config.abc.json'),
      getStringFromFile(path) {
        const name = path.split('/').at(-2);
        return JSON.stringify({ name, uuids: [], scenes: {}, extensionMap: {}, deps: ['internal'],
          hasPreloadScript: name === 'bad', importBase: 'import', nativeBase: 'native' });
      },
    } },
  };
  const System = { register(id, deps, define) {
    if (!id.endsWith('/Bootstrap.ts')) return;
    const module = define((key, value) => {
      if (typeof key === 'string') api[key] = value;
      else Object.assign(api, key);
      return value;
    });
    module.setters[0](cc);
    module.execute();
  } };
  runInNewContext(script, { System, console });
  const loader = new api.Bootstrap();
  loader.onLoad();
  const request = (requestId, name) => bridge.onNative(requestId === 1 ? 'OPEN_GAME' : 'SWITCH_GAME',
    JSON.stringify({ requestId, scene: 'Start', engineVersion: '3.8.7', md5Version: 'abc', bundleUrl: directory + name }));
  return { bridge, api, messages, request, released, loader };
}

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

test('built Bootstrap blocks scripts, traversal and stale completions', async () => {
  const { messages, request, loader } = launch();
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
});
