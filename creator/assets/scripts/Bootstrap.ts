import { _decorator, AssetManager, assetManager, Component, director, EventTarget, native, SceneAsset } from 'cc';
import { NATIVE } from 'cc/env';

interface GameRequest {
    requestId: number;
    engineVersion: string;
    bundleUrl: string;
    md5Version?: string;
    scene: string;
}

function send(event: string, data: object): void {
    if (NATIVE) native.bridge.sendToNative(event, JSON.stringify(data));
}

/** Shipped game components can subscribe here without replacing the single JSB callback. */
export const hostEvents = new EventTarget();
let currentRequestId = 0;
export function sendGameEvent(name: string, data: unknown): void {
    send('GAME_EVENT', { name, data, requestId: currentRequestId });
}
export function closeGame(): void {
    send('CLOSE_GAME', { requestId: currentRequestId });
}

/** Android verifies and installs the whole resource bundle before sending its absolute directory. */
function mount(request: GameRequest): AssetManager.Bundle {
    if (request.engineVersion !== '3.8.7') throw new Error('Expected a Creator 3.8.7 bundle');
    const directory = request.bundleUrl.replace(/\/+$/, '');
    const files = native.fileUtils.getWritablePath().replace(/\/+$/, '') + '/cocos-sdk/v1/';
    const name = directory.slice(directory.lastIndexOf('/') + 1);
    const hash = request.md5Version || '';
    if (!directory.startsWith(files) || !/^[a-f0-9]{64}\/[A-Za-z0-9][\w-]{0,63}$/.test(directory.slice(files.length)) ||
        ['internal', 'main', 'resources', 'start-scene'].indexOf(name) !== -1 || !/^[\w-]{0,64}$/.test(hash)) {
        throw new Error('Invalid local bundle directory or version');
    }
    const base = directory + '/';
    const path = base + 'cc.config.' + (hash ? hash + '.' : '') + 'json';
    if (!native.fileUtils.isFileExist(path)) throw new Error('Bundle configuration missing');
    const config = JSON.parse(native.fileUtils.getStringFromFile(path).replace(/^\uFEFF/, ''));
    if (config.name !== name || (config.hasPreloadScript !== undefined && config.hasPreloadScript !== false) ||
        !Array.isArray(config.uuids) || !config.extensionMap || Array.isArray(config.extensionMap) ||
        (config.deps !== undefined && !Array.isArray(config.deps)) ||
        !config.scenes || config.importBase !== 'import' || config.nativeBase !== 'native') {
        throw new Error('Expected a script-free Android resource bundle');
    }
    for (const dependency of config.deps || []) {
        if (['internal', 'main', 'resources'].indexOf(dependency) < 0 || !assetManager.getBundle(dependency)) {
            throw new Error('Unresolved built-in bundle: ' + dependency);
        }
    }
    const existing = assetManager.getBundle(name);
    if (existing) {
        if (existing.base !== base) throw new Error('Bundle name already mounted at another path');
        return existing;
    }
    // Bypass the native bundle downloader and its index.js / index.jsc preload path.
    const bundle = new AssetManager.Bundle();
    bundle.init({ ...config, base });
    return bundle;
}

function unmount(bundle: AssetManager.Bundle): void {
    bundle.releaseAll();
    assetManager.removeBundle(bundle);
}

@_decorator.ccclass('Bootstrap')
export class Bootstrap extends Component {
    private active: AssetManager.Bundle | null = null;
    private pending: GameRequest | null = null;
    private loading = false;
    private stopped = false;

    protected onLoad(): void {
        if (!NATIVE) return;
        director.addPersistRootNode(this.node);
        native.bridge.onNative = this.receive;
        send('READY', {});
    }

    protected onDestroy(): void {
        if (!NATIVE) return;
        this.stopped = true;
        currentRequestId = 0;
        this.pending = null;
        if (native.bridge.onNative === this.receive) native.bridge.onNative = () => {};
        director.removePersistRootNode(this.node);
        if (this.active) unmount(this.active);
        this.active = null;
    }

    private readonly receive = (event: string, raw?: string | null): void => {
        if (this.stopped) return;
        if (event === 'HOST_EVENT') {
            try { hostEvents.emit('HOST_EVENT', JSON.parse(raw || '{}')); }
            catch (error) { console.warn('Invalid HOST_EVENT', error); }
            return;
        }
        if (event !== 'OPEN_GAME' && event !== 'SWITCH_GAME') return;
        let requestId = 0;
        try {
            const request: GameRequest = JSON.parse(raw || '{}');
            if (!Number.isSafeInteger(request.requestId) || request.requestId <= 0) throw new Error('Invalid requestId');
            requestId = request.requestId;
            if (typeof request.scene !== 'string' || !request.scene.trim()) throw new Error('Missing scene');
            this.pending = request;
            void this.drain();
        } catch (error) {
            send('GAME_ERROR', { requestId, message: String(error) });
        }
    };

    // One director transition at a time. A newer selection supersedes any unfinished scene load.
    private async drain(): Promise<void> {
        if (this.loading) return;
        this.loading = true;
        try {
            while (this.pending && !this.stopped) {
                const next = this.pending;
                this.pending = null;
                await this.open(next);
            }
        } finally {
            this.loading = false;
        }
    }

    private async open(request: GameRequest): Promise<void> {
        const { requestId } = request;
        let candidate: AssetManager.Bundle | undefined;
        let last = -1;
        const progress = (percent: number): void => {
            if (this.stopped || this.pending || percent <= last) return;
            last = percent;
            send('PROGRESS', { requestId, percent });
        };
        try {
            progress(0);
            const bundle = candidate = mount(request);
            if (!bundle.getSceneInfo(request.scene)) throw new Error('Scene not in bundle: ' + request.scene);
            const scene = await new Promise<SceneAsset>((resolve, reject) => {
                bundle.loadScene(request.scene, (done, total) => {
                    if (total > 0) progress(Math.min(99, Math.floor(100 * done / total)));
                }, (error, asset) => error ? reject(error) : resolve(asset));
            });
            if (this.pending || this.stopped) return;
            await new Promise<void>((resolve, reject) => {
                director.runScene(scene, () => { currentRequestId = requestId; }, error => error ? reject(error) : resolve());
            });
            if (this.stopped) return;
            const previous = this.active;
            this.active = bundle;
            if (previous && previous !== bundle) unmount(previous);
            if (!this.pending) {
                progress(100);
                send('GAME_READY', { requestId });
            }
        } catch (error) {
            if (!this.stopped && !this.pending) send('GAME_ERROR', { requestId, message: String(error) });
        } finally {
            if (candidate && candidate !== this.active && assetManager.getBundle(candidate.name) === candidate) {
                unmount(candidate);
            }
        }
    }
}
