#include <android/asset_manager_jni.h>
#include <android/input.h>
#include <android/native_window_jni.h>
#include <game-activity/GameActivity.h>
#include <jni.h>
#include <string>
#include "platform/java/jni/JniHelper.h"

namespace {
struct EmbeddedEngine {
    GameActivity activity{};
    GameActivityCallbacks callbacks{};
    ANativeWindow *window{nullptr};
    jobject assets{nullptr};
    std::string files;

    void detach() {
        if (!window) return;
        callbacks.onNativeWindowDestroyed(&activity, window);
        ANativeWindow_release(window);
        window = nullptr;
    }
};
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_cocos_lib_EmbeddedEngine_create(JNIEnv *env, jobject, jobject host, jobject context,
                                        jobject assets, jstring files, jint sdkVersion) {
    auto *engine = new EmbeddedEngine();
    auto &activity = engine->activity;
    activity.env = env;
    env->GetJavaVM(&activity.vm);
    activity.assetManager = AAssetManager_fromJava(env, assets);
    if (!activity.assetManager) {
        delete engine;
        return 0;
    }
    const char *path = env->GetStringUTFChars(files, nullptr);
    if (!path) {
        delete engine;
        return 0;
    }
    engine->files = path;
    env->ReleaseStringUTFChars(files, path);
    engine->assets = env->NewGlobalRef(assets);
    cc::JniHelper::init(env, context);
    cc::JniHelper::setActivity(host);
    activity.javaGameActivity = cc::JniHelper::getActivity();
    activity.internalDataPath = engine->files.c_str();
    activity.externalDataPath = activity.internalDataPath;
    activity.obbPath = "";
    activity.sdkVersion = sdkVersion;
    activity.callbacks = &engine->callbacks;
    GameActivity_onCreate(&activity, nullptr, 0);
    if (!activity.instance) {
        cc::JniHelper::onDestroy();
        env->DeleteGlobalRef(engine->assets);
        delete engine;
        return 0;
    }
    return reinterpret_cast<jlong>(engine);
}

extern "C" JNIEXPORT void JNICALL
Java_com_cocos_lib_EmbeddedEngine_setRunning(JNIEnv *, jobject, jlong handle, jboolean running) {
    auto *engine = reinterpret_cast<EmbeddedEngine *>(handle);
    auto *activity = &engine->activity;
    if (running) {
        engine->callbacks.onStart(activity);
        engine->callbacks.onResume(activity);
        engine->callbacks.onWindowFocusChanged(activity, true);
    } else {
        engine->callbacks.onWindowFocusChanged(activity, false);
        engine->callbacks.onPause(activity);
        engine->callbacks.onStop(activity);
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_cocos_lib_EmbeddedEngine_setSurface(JNIEnv *env, jobject, jlong handle, jobject surface) {
    auto *engine = reinterpret_cast<EmbeddedEngine *>(handle);
    engine->detach();
    if (!surface) return JNI_TRUE;
    engine->window = ANativeWindow_fromSurface(env, surface);
    if (!engine->window) return JNI_FALSE;
    engine->callbacks.onNativeWindowCreated(&engine->activity, engine->window);
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_cocos_lib_EmbeddedEngine_resize(JNIEnv *, jobject, jlong handle, jint width, jint height) {
    auto *engine = reinterpret_cast<EmbeddedEngine *>(handle);
    if (engine->window) {
        engine->callbacks.onNativeWindowResized(&engine->activity, engine->window, width, height);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_cocos_lib_EmbeddedEngine_touch(JNIEnv *env, jobject, jlong handle, jint action, jint count,
                                       jfloatArray points, jlong eventTime, jlong downTime, jint deviceId) {
    auto *engine = reinterpret_cast<EmbeddedEngine *>(handle);
    constexpr int capacity = GAMEACTIVITY_MAX_NUM_POINTERS_IN_MOTION_EVENT;
    const int changed = (action & AMOTION_EVENT_ACTION_POINTER_INDEX_MASK) >> AMOTION_EVENT_ACTION_POINTER_INDEX_SHIFT;
    if (!engine->window || count < 1 || count > capacity || changed >= count) return;
    jfloat coordinates[capacity * 4];
    env->GetFloatArrayRegion(points, 0, count * 4, coordinates);
    GameActivityMotionEvent event{};
    event.deviceId = deviceId;
    event.source = AINPUT_SOURCE_TOUCHSCREEN;
    event.action = action;
    event.pointerCount = count;
    event.eventTime = eventTime;
    event.downTime = downTime;
    event.precisionX = event.precisionY = 1;
    for (int index = 0; index < count; ++index) {
        auto &pointer = event.pointers[index];
        const auto *point = coordinates + index * 4;
        pointer.id = static_cast<int>(point[0]);
        pointer.toolType = static_cast<int>(point[1]);
        pointer.axisValues[AMOTION_EVENT_AXIS_X] = point[2];
        pointer.axisValues[AMOTION_EVENT_AXIS_Y] = point[3];
    }
    engine->callbacks.onTouchEvent(&engine->activity, &event);
}

extern "C" JNIEXPORT void JNICALL
Java_com_cocos_lib_EmbeddedEngine_destroy(JNIEnv *env, jobject, jlong handle) {
    auto *engine = reinterpret_cast<EmbeddedEngine *>(handle);
    engine->detach();
    engine->callbacks.onDestroy(&engine->activity);
    env->DeleteGlobalRef(engine->assets);
    delete engine;
}
