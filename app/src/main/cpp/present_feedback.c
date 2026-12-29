// Reads the times at which buffers really reached the screen (EGL_ANDROID_get_frame_timestamps).
// Android has no Java API for this, so these few calls go through JNI.
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <jni.h>
#include <stdint.h>
#include <string.h>

static PFNEGLGETNEXTFRAMEIDANDROIDPROC getNextFrameId;
static PFNEGLGETFRAMETIMESTAMPSUPPORTEDANDROIDPROC getSupported;
static PFNEGLGETFRAMETIMESTAMPSANDROIDPROC getTimestamps;

JNIEXPORT jboolean JNICALL
Java_com_freesmoothvideo_app_gl_PresentFeedback_enable(JNIEnv *env, jclass type, jlong display, jlong surface) {
    (void)env; (void)type;
    EGLDisplay d = (EGLDisplay)(intptr_t)display;
    EGLSurface s = (EGLSurface)(intptr_t)surface;
    const char *extensions = eglQueryString(d, EGL_EXTENSIONS);
    if (!extensions || !strstr(extensions, "EGL_ANDROID_get_frame_timestamps")) return JNI_FALSE;
    getNextFrameId = (PFNEGLGETNEXTFRAMEIDANDROIDPROC)eglGetProcAddress("eglGetNextFrameIdANDROID");
    getSupported = (PFNEGLGETFRAMETIMESTAMPSUPPORTEDANDROIDPROC)eglGetProcAddress("eglGetFrameTimestampSupportedANDROID");
    getTimestamps = (PFNEGLGETFRAMETIMESTAMPSANDROIDPROC)eglGetProcAddress("eglGetFrameTimestampsANDROID");
    if (!getNextFrameId || !getSupported || !getTimestamps) return JNI_FALSE;
    if (!eglSurfaceAttrib(d, s, EGL_TIMESTAMPS_ANDROID, EGL_TRUE)) return JNI_FALSE;
    return getSupported(d, s, EGL_DISPLAY_PRESENT_TIME_ANDROID) ? JNI_TRUE : JNI_FALSE;
}

// The ID of the frame the next eglSwapBuffers will send, or -1.
JNIEXPORT jlong JNICALL
Java_com_freesmoothvideo_app_gl_PresentFeedback_nextFrameId(JNIEnv *env, jclass type, jlong display, jlong surface) {
    (void)env; (void)type;
    EGLuint64KHR id = 0;
    if (!getNextFrameId((EGLDisplay)(intptr_t)display, (EGLSurface)(intptr_t)surface, &id)) return -1;
    return (jlong)id;
}

// When the GPU had finished the picture, in nanoseconds, or -1 where the phone does not say.
JNIEXPORT jlong JNICALL
Java_com_freesmoothvideo_app_gl_PresentFeedback_readyTime(JNIEnv *env, jclass type, jlong display, jlong surface, jlong id) {
    (void)env; (void)type;
    const EGLint name = EGL_RENDERING_COMPLETE_TIME_ANDROID;
    EGLDisplay d = (EGLDisplay)(intptr_t)display;
    EGLSurface s = (EGLSurface)(intptr_t)surface;
    EGLnsecsANDROID time = EGL_TIMESTAMP_INVALID_ANDROID;
    if (getSupported(d, s, name) && !getTimestamps(d, s, (EGLuint64KHR)id, 1, &name, &time)) {
        eglGetError();
        return -1;
    }
    return (jlong)time;
}

// The present time in nanoseconds, -2 while not known yet, or -1 when it will never be known.
JNIEXPORT jlong JNICALL
Java_com_freesmoothvideo_app_gl_PresentFeedback_presentTime(JNIEnv *env, jclass type, jlong display, jlong surface, jlong id) {
    (void)env; (void)type;
    const EGLint name = EGL_DISPLAY_PRESENT_TIME_ANDROID;
    EGLnsecsANDROID time = EGL_TIMESTAMP_INVALID_ANDROID;
    if (!getTimestamps((EGLDisplay)(intptr_t)display, (EGLSurface)(intptr_t)surface, (EGLuint64KHR)id, 1, &name, &time)) {
        eglGetError(); // the system forgets old frames; that is not a failure
        return -1;
    }
    return (jlong)time;
}
