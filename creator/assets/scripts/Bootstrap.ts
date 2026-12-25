import { _decorator, AssetManager, assetManager, Canvas, Component, director, EventTarget, game, native,
    ResolutionPolicy, SafeArea, SceneAsset, UITransform, view, Widget } from 'cc';
import { NATIVE } from 'cc/env';

export type GameExtraValue = string | number | boolean | null | readonly GameExtraValue[] |
    { readonly [key: string]: GameExtraValue };

export interface GameUser {
    readonly userId: string;
    readonly nickname?: string;
    readonly avatar?: string;
}

/** Public per-launch data. The descriptor URL stays on Android. */
export interface GameLoadParams {
    readonly language: string;
    readonly roomId?: string;
    readonly user?: GameUser;
    readonly extras: { readonly [key: string]: GameExtraValue };
    // Flat fields are retained for existing games when a user is present.
    readonly userId?: string;
    readonly nickname?: string;
    readonly avatar?: string;
}

interface GameRequest {
    requestId: number;
    engineVersion: string;
    bundleUrl: string;
    scriptBundle?: string;
    roomSafeArea?: boolean;
    loadParams?: GameLoadParams;
    md5Version?: string;
    scene: string;
}

function send(event: string, data: object): void {
    if (NATIVE) native.bridge.sendToNative(event, JSON.stringify(data));
}

/** Game components can subscribe here without replacing the single JSB callback. */
export const hostEvents = new EventTarget();
let currentRequestId = 0;
let currentLoadParams: GameLoadParams | null = null;

// Only traverse our own JSON.parse result. The scene and both event channels share this snapshot.
function freezeLoadParams(params?: GameLoadParams | null): GameLoadParams | null {
    if (!params || typeof params !== 'object') return null;
    const pending: object[] = [params];
    while (pending.length) {
        const node = pending.pop()! as Record<string, unknown>;
        for (const key of Object.keys(node)) {
            const value = node[key];
            if (value !== null && typeof value === 'object') pending.push(value);
        }
        Object.freeze(node);
    }
    return params;
}

/** Available during scene onLoad. Legacy launches have no explicit parameters. */
export function getGameLoadParams(): GameLoadParams | null {
    return currentLoadParams;
}

export function sendGameEvent(name: string, data: unknown): void {
    send('GAME_EVENT', { name, data, requestId: currentRequestId });
}
export function closeGame(): void {
    send('CLOSE_GAME', { requestId: currentRequestId });
}

/** Android verifies and installs the entire bundle before sending its absolute directory. */
function mount(request: GameRequest): AssetManager.Bundle {
    if (request.engineVersion !== '3.8.7') throw new Error('Expected a Creator 3.8.7 bundle');
    if (typeof request.bundleUrl !== 'string') throw new Error('Missing local bundle directory');
    const directory = request.bundleUrl.replace(/\/+$/, '');
    const writable = native.fileUtils.getWritablePath().replace(/\/+$/, '');
    const files = writable + '/cocos-sdk/v1/';
    const name = directory.slice(directory.lastIndexOf('/') + 1);
    const { md5Version: hash = '', scriptBundle } = request;
    const scripted = scriptBundle !== undefined;
    if (!writable.startsWith('/') || !directory.startsWith(files) ||
        !/^[a-f0-9]{64}\/[A-Za-z0-9][\w-]{0,63}$/.test(directory.slice(files.length)) ||
        ['internal', 'main', 'resources', 'start-scene'].indexOf(name) !== -1 ||
        typeof hash !== 'string' || !/^[\w-]{0,64}$/.test(hash) ||
        (scripted && (scriptBundle !== name || !hash))) {
        throw new Error('Invalid local bundle directory or version');
    }
    const base = directory + '/';
    const path = base + 'cc.config.' + (hash ? hash + '.' : '') + 'json';
    if (!native.fileUtils.isFileExist(path)) throw new Error('Bundle configuration missing');
    const config = JSON.parse(native.fileUtils.getStringFromFile(path).replace(/^\uFEFF/, ''));
    if (config.name !== name || (config.hasPreloadScript === undefined ? false : config.hasPreloadScript) !== scripted ||
        (config.encrypted !== undefined && config.encrypted !== false) ||
        !Array.isArray(config.uuids) || !config.extensionMap || typeof config.extensionMap !== 'object' ||
        Array.isArray(config.extensionMap) || !config.scenes || typeof config.scenes !== 'object' || Array.isArray(config.scenes) ||
        (config.deps !== undefined && !Array.isArray(config.deps)) ||
        config.importBase !== 'import' || config.nativeBase !== 'native') {
        throw new Error('Invalid Android bundle configuration');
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
    bundle.init({ ...config, base, hasPreloadScript: false });
    return bundle;
}

// SystemJS registrations outlive bundle.releaseAll(). A new version needs a fresh runtime.
const loadedScripts = new Map<string, { path: string; ready: Promise<unknown> }>();
function loadBundleScript(bundle: AssetManager.Bundle, hash: string): Promise<unknown> {
    const { name, base } = bundle;
    const path = base + 'index.' + hash + '.js';
    const loaded = loadedScripts.get(name);
    if (loaded) {
        if (loaded.path !== path) throw new Error('Bundle script version changed; restart the runtime');
        return loaded.ready;
    }
    if (!native.fileUtils.isFileExist(path)) throw new Error('Missing local bundle script: ' + name);
    const runtime = globalThis as unknown as {
        require(path: string): void;
        System: { import(id: string): Promise<unknown> };
    };
    runtime.require(path);
    const ready = runtime.System.import('virtual:///prerequisite-imports/' + name);
    loadedScripts.set(name, { path, ready });
    return ready;
}

function unmount(bundle: AssetManager.Bundle): void {
    bundle.releaseAll();
    assetManager.removeBundle(bundle);
}

@_decorator.ccclass('Bootstrap')
export class Bootstrap extends Component {
    private active: AssetManager.Bundle | null = null;
    private exitEvent = '';
    private restoreResolution?: () => void;
    private roomLayout = false;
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
        currentLoadParams = null;
        this.pending = null;
        if (native.bridge.onNative === this.receive) native.bridge.onNative = () => {};
        if (this.exitEvent) game.off(this.exitEvent, closeGame);
        director.removePersistRootNode(this.node);
        if (this.active) unmount(this.active);
        this.active = null;
    }

    private readonly receive = (event: string, raw?: string | null): void => {
        if (this.stopped) return;
        if (event === 'HOST_EVENT') {
            try {
                const message = JSON.parse(raw || '{}');
                if (message.name === 'GAME_LOAD_PARAMS') {
                    currentLoadParams = freezeLoadParams(message.data);
                    game.emit('GAME_LOAD_PARAMS', currentLoadParams);
                } else if (message.name === 'GAME_VIEW_INFO_CHANGED') {
                    this.refreshSafeArea();
                    game.emit('GAME_VIEW_INFO_CHANGED', message.data);
                }
                hostEvents.emit('HOST_EVENT', message);
            } catch (error) { console.warn('Invalid HOST_EVENT', error); }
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

    // Expand the canvas under the room overlays. Only SafeArea nodes inset their content.
    private setLayout(room: boolean, design?: { width: number, height: number }): void {
        const { width, height } = view.getDesignResolutionSize();
        if (!this.restoreResolution) {
            const policy = view.getResolutionPolicy();
            this.restoreResolution = () => view.setDesignResolutionSize(width, height, policy);
        }
        this.roomLayout = room;
        const w = design?.width ?? width;
        const h = design?.height ?? height;
        const fill = h >= w ? ResolutionPolicy.FIXED_WIDTH : ResolutionPolicy.FIXED_HEIGHT;
        view.setDesignResolutionSize(w, h, room ? fill : ResolutionPolicy.SHOW_ALL);
    }

    private refreshSafeArea(): void {
        const scene = director.getScene();
        if (!scene) return;
        if (!this.roomLayout) this.setLayout(true);
        // A seat or chat layout change need not resize the Android surface.
        for (const area of scene.getComponentsInChildren(SafeArea)) {
            area.symmetric = false;
            if (!area.enabledInHierarchy) continue;
            area.updateArea();
            // Creator only invalidates ALWAYS widgets when a parent changes size.
            for (const widget of area.node.getComponentsInChildren(Widget)) {
                if (widget.node !== area.node && widget.enabledInHierarchy &&
                    widget.alignMode === Widget.AlignMode.ON_WINDOW_RESIZE) widget.setDirty();
            }
        }
    }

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
        let finished = false;
        const progress = (percent: number): void => {
            if (finished || this.stopped || this.pending || percent <= last) return;
            last = percent;
            send('PROGRESS', { requestId, percent });
        };
        try {
            progress(0);
            const bundle = candidate = mount(request);
            if (!bundle.getSceneInfo(request.scene)) throw new Error('Scene not in bundle: ' + request.scene);
            if (request.scriptBundle) await loadBundleScript(bundle, request.md5Version!);
            if (this.stopped || this.pending) return;
            const scene = await new Promise<SceneAsset>((resolve, reject) => {
                bundle.loadScene(request.scene, (done, total) => {
                    if (total > 0) progress(Math.min(99, Math.floor(100 * done / total)));
                }, (error, asset) => error ? reject(error) : resolve(asset));
            });
            if (this.pending || this.stopped) return;
            const size = request.scriptBundle || request.roomSafeArea
                ? scene.scene?.getComponentInChildren(Canvas)?.node.getComponent(UITransform)?.contentSize.clone()
                : undefined;
            await new Promise<void>((resolve, reject) => {
                director.runScene(scene, () => {
                    currentRequestId = requestId;
                    currentLoadParams = freezeLoadParams(request.loadParams);
                    this.restoreResolution?.();
                    this.restoreResolution = undefined;
                    this.roomLayout = false;
                    const design = size && size.width > 0 && size.height > 0 ? size : undefined;
                    if (request.roomSafeArea) {
                        // SafeArea.onEnable reads the native insets during scene activation.
                        for (const area of scene.scene?.getComponentsInChildren(SafeArea) ?? []) {
                            area.symmetric = false;
                        }
                        this.setLayout(true, design);
                    } else if (design) {
                        this.setLayout(false, design);
                    }
                }, error => error ? reject(error) : resolve());
            });
            if (this.stopped) return;
            const previous = this.active;
            this.active = bundle;
            if (this.exitEvent) game.off(this.exitEvent, closeGame);
            this.exitEvent = request.scriptBundle ? request.scriptBundle + ':exit' : '';
            if (this.exitEvent) game.on(this.exitEvent, closeGame);
            if (previous && previous !== bundle) unmount(previous);
            if (!this.pending) {
                progress(100);
                send('GAME_READY', { requestId });
            }
        } catch (error) {
            if (!this.stopped && !this.pending) send('GAME_ERROR', { requestId, message: String(error) });
        } finally {
            finished = true;
            if (candidate && candidate !== this.active && assetManager.getBundle(candidate.name) === candidate) {
                unmount(candidate);
            }
        }
    }
}
