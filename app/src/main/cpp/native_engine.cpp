#include <jni.h>
#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <android/log.h>
#include <linux/usbdevice_fs.h>
#include <sys/ioctl.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <vector>

#include "cpu.h"
#include "net.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "PointGuideNative", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "PointGuideNative", __VA_ARGS__)

namespace {

constexpr int kInputSize = 320;
constexpr int kNumClasses = 80;
constexpr int kPatchW = 24;
constexpr int kPatchH = 32;
constexpr int kHistBins = 64; // 8x8 normalized chromaticity histogram (R/(R+G+B), G/(R+G+B))

struct DetBox {
    float x1, y1, x2, y2;
    float conf;
    int cls;
};

struct TrackerState {
    bool active = false;
    float lastX1 = 0, lastY1 = 0, lastX2 = 0, lastY2 = 0;
    float initArea = 0;
    std::vector<float> tmpl;      // kPatchW * kPatchH zero-mean unit-norm
    std::vector<float> initHist;  // kHistBins L2-normalized

    bool hasRef = false;
    float refArea = 0;
    std::vector<float> refTmpl;
    std::vector<float> refHist;
};

std::mutex g_netMutex;
ncnn::Net g_net;
bool g_netReady = false;

std::mutex g_trackMutex;
TrackerState g_track;

inline uint8_t rgbToGray(uint8_t r, uint8_t g, uint8_t b) {
    return static_cast<uint8_t>((77 * r + 150 * g + 29 * b) >> 8);
}

void buildGrayFrame(const uint8_t* rgba, int srcW, int srcH, int dstW, int dstH, std::vector<uint8_t>& outGray) {
    outGray.resize(dstW * dstH);
    for (int y = 0; y < dstH; ++y) {
        int sy = std::min(srcH - 1, (y * srcH) / dstH);
        const uint8_t* row = rgba + sy * srcW * 4;
        for (int x = 0; x < dstW; ++x) {
            int sx = std::min(srcW - 1, (x * srcW) / dstW);
            const uint8_t* px = row + sx * 4;
            outGray[y * dstW + x] = rgbToGray(px[0], px[1], px[2]);
        }
    }
}

bool extractNormalizedPatch(
    const std::vector<uint8_t>& gray, int gw, int gh,
    float x1, float y1, float x2, float y2,
    std::vector<float>& outVec
) {
    if (x2 <= x1 || y2 <= y1) return false;
    outVec.resize(kPatchW * kPatchH);
    double sum = 0.0;
    for (int py = 0; py < kPatchH; ++py) {
        float fy = (y1 + ((py + 0.5f) / kPatchH) * (y2 - y1)) * (gh - 1);
        int iy = std::clamp(static_cast<int>(std::lround(fy)), 0, gh - 1);
        for (int px = 0; px < kPatchW; ++px) {
            float fx = (x1 + ((px + 0.5f) / kPatchW) * (x2 - x1)) * (gw - 1);
            int ix = std::clamp(static_cast<int>(std::lround(fx)), 0, gw - 1);
            float v = static_cast<float>(gray[iy * gw + ix]);
            outVec[py * kPatchW + px] = v;
            sum += v;
        }
    }
    double mean = sum / outVec.size();
    double sq = 0.0;
    for (float& v : outVec) {
        v -= static_cast<float>(mean);
        sq += v * v;
    }
    if (sq < 1e-3) return false;
    float invNorm = static_cast<float>(1.0 / std::sqrt(sq));
    for (float& v : outVec) v *= invNorm;
    return true;
}

bool extractChromaHist(
    const uint8_t* rgba, int w, int h,
    float x1, float y1, float x2, float y2,
    std::vector<float>& outHist
) {
    int px1 = std::clamp(static_cast<int>(std::floor(x1 * w)), 0, w - 1);
    int py1 = std::clamp(static_cast<int>(std::floor(y1 * h)), 0, h - 1);
    int px2 = std::clamp(static_cast<int>(std::ceil(x2 * w)), px1 + 1, w);
    int py2 = std::clamp(static_cast<int>(std::ceil(y2 * h)), py1 + 1, h);
    outHist.assign(kHistBins, 0.0f);
    int stepX = std::max(1, (px2 - px1) / 32);
    int stepY = std::max(1, (py2 - py1) / 32);
    int count = 0;
    for (int y = py1; y < py2; y += stepY) {
        const uint8_t* row = rgba + y * w * 4;
        for (int x = px1; x < px2; x += stepX) {
            const uint8_t* p = row + x * 4;
            int r = p[0], g = p[1], b = p[2];
            int total = r + g + b + 1;
            int br = std::min(7, (r * 8) / total);
            int bg = std::min(7, (g * 8) / total);
            outHist[br * 8 + bg] += 1.0f;
            ++count;
        }
    }
    if (count == 0) return false;
    double mean = 0.0;
    for (float v : outHist) mean += v;
    mean /= kHistBins;
    double sq = 0.0;
    for (float& v : outHist) {
        v -= static_cast<float>(mean);
        sq += v * v;
    }
    if (sq < 1e-6) return false;
    float inv = static_cast<float>(1.0 / std::sqrt(sq));
    for (float& v : outHist) v *= inv;
    return true;
}

inline float dotVec(const std::vector<float>& a, const std::vector<float>& b) {
    float s = 0.0f;
    for (size_t i = 0; i < a.size(); ++i) s += a[i] * b[i];
    return s;
}

float boxIou(const DetBox& a, const DetBox& b) {
    float ix1 = std::max(a.x1, b.x1);
    float iy1 = std::max(a.y1, b.y1);
    float ix2 = std::min(a.x2, b.x2);
    float iy2 = std::min(a.y2, b.y2);
    float iw = std::max(0.0f, ix2 - ix1);
    float ih = std::max(0.0f, iy2 - iy1);
    float inter = iw * ih;
    float areaA = std::max(0.0f, a.x2 - a.x1) * std::max(0.0f, a.y2 - a.y1);
    float areaB = std::max(0.0f, b.x2 - b.x1) * std::max(0.0f, b.y2 - b.y1);
    return inter / std::max(1e-9f, areaA + areaB - inter);
}

} // namespace

extern "C" {

// Only take over the UVC kernel driver. A competing USB application must keep its claim.
JNIEXPORT jboolean JNICALL
Java_com_pointguide_android_NativeEngine_nativeClaimUvcVideoDriver(
    JNIEnv*, jobject, jint fd, jint interfaceId
) {
    usbdevfs_disconnect_claim claim{};
    claim.interface = static_cast<unsigned int>(interfaceId);
    claim.flags = USBDEVFS_DISCONNECT_CLAIM_IF_DRIVER;
    std::memcpy(claim.driver, "uvcvideo", sizeof("uvcvideo"));
    return ioctl(fd, USBDEVFS_DISCONNECT_CLAIM, &claim) == 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_pointguide_android_NativeEngine_nativeInit(
    JNIEnv* env, jobject /*thiz*/, jobject assetManager, jboolean useVulkan
) {
    std::lock_guard<std::mutex> lock(g_netMutex);
    g_net.clear();
    g_netReady = false;

    AAssetManager* mgr = AAssetManager_fromJava(env, assetManager);
    if (!mgr) {
        LOGE("AAssetManager_fromJava failed");
        return JNI_FALSE;
    }

    ncnn::set_cpu_powersave(2); // prefer big cores on mobile SoCs
    ncnn::Option opt;
    opt.num_threads = std::min(4, std::max(2, ncnn::get_big_cpu_count()));
    bool vulkanActive = false;
#if NCNN_VULKAN
    if (useVulkan && ncnn::get_gpu_count() > 0) {
        opt.use_vulkan_compute = true;
        vulkanActive = true;
    } else {
        opt.use_vulkan_compute = false;
    }
#else
    (void)useVulkan;
    opt.use_vulkan_compute = false;
#endif
    opt.use_fp16_packed = true;
    opt.use_fp16_storage = true;
    opt.use_fp16_arithmetic = true;
    g_net.opt = opt;

    if (g_net.load_param(mgr, "model.ncnn.param") != 0) {
        LOGE("Failed to load model.ncnn.param");
        return JNI_FALSE;
    }
    if (g_net.load_model(mgr, "model.ncnn.bin") != 0) {
        LOGE("Failed to load model.ncnn.bin");
        return JNI_FALSE;
    }
    g_netReady = true;
    if (vulkanActive) {
        LOGI("YOLOv8n NCNN initialized (Vulkan GPU FP16)");
    } else {
        LOGI("YOLOv8n NCNN initialized (CPU ARM64 FP16 big-core, threads=%d, NCNN_VULKAN=0)", opt.num_threads);
    }
    return JNI_TRUE;
}

JNIEXPORT jfloatArray JNICALL
Java_com_pointguide_android_NativeEngine_nativeDetectRgba(
    JNIEnv* env, jobject /*thiz*/, jbyteArray rgbaArray, jint width, jint height,
    jfloat confThreshold, jintArray allowedClasses
) {
    if (!rgbaArray || width <= 0 || height <= 0) {
        return env->NewFloatArray(0);
    }

    jbyte* rgbaPtr = env->GetByteArrayElements(rgbaArray, nullptr);
    if (!rgbaPtr) return env->NewFloatArray(0);

    bool classAllowed[kNumClasses];
    if (allowedClasses == nullptr || env->GetArrayLength(allowedClasses) == 0) {
        std::fill(std::begin(classAllowed), std::end(classAllowed), true);
    } else {
        std::fill(std::begin(classAllowed), std::end(classAllowed), false);
        jsize nCls = env->GetArrayLength(allowedClasses);
        jint* clsPtr = env->GetIntArrayElements(allowedClasses, nullptr);
        for (jsize i = 0; i < nCls; ++i) {
            if (clsPtr[i] >= 0 && clsPtr[i] < kNumClasses) classAllowed[clsPtr[i]] = true;
        }
        env->ReleaseIntArrayElements(allowedClasses, clsPtr, JNI_ABORT);
    }

    float scale = std::min(static_cast<float>(kInputSize) / width, static_cast<float>(kInputSize) / height);
    int newW = std::max(1, static_cast<int>(std::round(width * scale)));
    int newH = std::max(1, static_cast<int>(std::round(height * scale)));
    int padW = kInputSize - newW;
    int padH = kInputSize - newH;
    int padLeft = padW / 2;
    int padTop = padH / 2;

    ncnn::Mat resized = ncnn::Mat::from_pixels_resize(
        reinterpret_cast<const unsigned char*>(rgbaPtr),
        ncnn::Mat::PIXEL_RGBA2RGB,
        width, height,
        newW, newH
    );
    env->ReleaseByteArrayElements(rgbaArray, rgbaPtr, JNI_ABORT);

    ncnn::Mat inPad;
    ncnn::copy_make_border(
        resized, inPad,
        padTop, padH - padTop,
        padLeft, padW - padLeft,
        ncnn::BORDER_CONSTANT, 114.0f
    );
    const float normVals[3] = {1.0f / 255.0f, 1.0f / 255.0f, 1.0f / 255.0f};
    inPad.substract_mean_normalize(nullptr, normVals);

    ncnn::Mat out;
    {
        std::lock_guard<std::mutex> lock(g_netMutex);
        if (!g_netReady) return env->NewFloatArray(0);
        ncnn::Extractor ex = g_net.create_extractor();
        ex.input("in0", inPad);
        if (ex.extract("out0", out) != 0) {
            return env->NewFloatArray(0);
        }
    }

    // out: w = 2100 proposals, h = 84 (cx, cy, w, h, 80 class scores)
    if (out.h < 4 + kNumClasses || out.w <= 0) {
        return env->NewFloatArray(0);
    }

    const float* cxRow = out.row(0);
    const float* cyRow = out.row(1);
    const float* bwRow = out.row(2);
    const float* bhRow = out.row(3);

    std::vector<DetBox> proposals;
    proposals.reserve(64);
    for (int i = 0; i < out.w; ++i) {
        float bestScore = 0.0f;
        int bestCls = -1;
        for (int c = 0; c < kNumClasses; ++c) {
            if (!classAllowed[c]) continue;
            float s = out.row(4 + c)[i];
            if (s > bestScore) {
                bestScore = s;
                bestCls = c;
            }
        }
        if (bestCls < 0 || bestScore < confThreshold) continue;

        float cx = cxRow[i];
        float cy = cyRow[i];
        float bw = bwRow[i];
        float bh = bhRow[i];
        float x1 = ((cx - bw * 0.5f) - padLeft) / (scale * width);
        float y1 = ((cy - bh * 0.5f) - padTop) / (scale * height);
        float x2 = ((cx + bw * 0.5f) - padLeft) / (scale * width);
        float y2 = ((cy + bh * 0.5f) - padTop) / (scale * height);

        x1 = std::clamp(x1, 0.0f, 1.0f);
        y1 = std::clamp(y1, 0.0f, 1.0f);
        x2 = std::clamp(x2, 0.0f, 1.0f);
        y2 = std::clamp(y2, 0.0f, 1.0f);
        if (x2 > x1 && y2 > y1 && (x2 - x1) * (y2 - y1) > 1e-5f) {
            proposals.push_back({x1, y1, x2, y2, bestScore, bestCls});
        }
    }

    // Class-agnostic NMS (matching detector.py agnostic_nms=True, iou=0.5)
    std::sort(proposals.begin(), proposals.end(), [](const DetBox& a, const DetBox& b) {
        return a.conf > b.conf;
    });
    std::vector<DetBox> kept;
    kept.reserve(proposals.size());
    std::vector<bool> suppressed(proposals.size(), false);
    for (size_t i = 0; i < proposals.size(); ++i) {
        if (suppressed[i]) continue;
        kept.push_back(proposals[i]);
        for (size_t j = i + 1; j < proposals.size(); ++j) {
            if (!suppressed[j] && boxIou(proposals[i], proposals[j]) > 0.50f) {
                suppressed[j] = true;
            }
        }
    }

    jfloatArray result = env->NewFloatArray(static_cast<jsize>(kept.size() * 6));
    if (!kept.empty()) {
        std::vector<jfloat> flat;
        flat.reserve(kept.size() * 6);
        for (const auto& d : kept) {
            flat.push_back(d.x1);
            flat.push_back(d.y1);
            flat.push_back(d.x2);
            flat.push_back(d.y2);
            flat.push_back(d.conf);
            flat.push_back(static_cast<jfloat>(d.cls));
        }
        env->SetFloatArrayRegion(result, 0, static_cast<jsize>(flat.size()), flat.data());
    }
    return result;
}

JNIEXPORT void JNICALL
Java_com_pointguide_android_NativeEngine_nativeTrackerStart(
    JNIEnv* env, jobject /*thiz*/, jbyteArray rgbaArray, jint width, jint height,
    jfloat x1, jfloat y1, jfloat x2, jfloat y2
) {
    if (!rgbaArray || width <= 0 || height <= 0) return;
    jbyte* rgbaPtr = env->GetByteArrayElements(rgbaArray, nullptr);
    if (!rgbaPtr) return;
    const auto* rgba = reinterpret_cast<const uint8_t*>(rgbaPtr);

    int gw = std::min(width, 160);
    int gh = std::max(2, (height * gw) / width);
    std::vector<uint8_t> gray;
    buildGrayFrame(rgba, width, height, gw, gh, gray);

    std::lock_guard<std::mutex> lock(g_trackMutex);
    g_track.active = false;
    if (extractNormalizedPatch(gray, gw, gh, x1, y1, x2, y2, g_track.tmpl) &&
        extractChromaHist(rgba, width, height, x1, y1, x2, y2, g_track.initHist)) {
        g_track.lastX1 = x1;
        g_track.lastY1 = y1;
        g_track.lastX2 = x2;
        g_track.lastY2 = y2;
        g_track.initArea = std::max(1e-6f, (x2 - x1) * (y2 - y1));
        g_track.active = true;
    }
    env->ReleaseByteArrayElements(rgbaArray, rgbaPtr, JNI_ABORT);
}

JNIEXPORT jfloatArray JNICALL
Java_com_pointguide_android_NativeEngine_nativeTrackerUpdate(
    JNIEnv* env, jobject /*thiz*/, jbyteArray rgbaArray, jint width, jint height
) {
    if (!rgbaArray || width <= 0 || height <= 0) return nullptr;
    std::lock_guard<std::mutex> lock(g_trackMutex);
    if (!g_track.active) return nullptr;

    jbyte* rgbaPtr = env->GetByteArrayElements(rgbaArray, nullptr);
    if (!rgbaPtr) return nullptr;
    const auto* rgba = reinterpret_cast<const uint8_t*>(rgbaPtr);

    int gw = std::min(width, 160);
    int gh = std::max(2, (height * gw) / width);
    std::vector<uint8_t> gray;
    buildGrayFrame(rgba, width, height, gw, gh, gray);

    float lastCx = 0.5f * (g_track.lastX1 + g_track.lastX2);
    float lastCy = 0.5f * (g_track.lastY1 + g_track.lastY2);
    float lastW = g_track.lastX2 - g_track.lastX1;
    float lastH = g_track.lastY2 - g_track.lastY1;

    float bestScore = -1.0f;
    float bestCx = lastCx, bestCy = lastCy, bestScale = 1.0f;
    std::vector<float> candVec;

    const float scales[3] = {0.94f, 1.0f, 1.06f};
    const float searchRadius = 0.14f;
    const float coarseStep = 0.02f;

    for (float sc : scales) {
        float w = lastW * sc;
        float h = lastH * sc;
        if (w * h < 0.25f * g_track.initArea || w * h > 3.0f * g_track.initArea) continue;
        for (float dy = -searchRadius; dy <= searchRadius + 1e-5f; dy += coarseStep) {
            for (float dx = -searchRadius; dx <= searchRadius + 1e-5f; dx += coarseStep) {
                float cx = lastCx + dx;
                float cy = lastCy + dy;
                float x1 = cx - w * 0.5f, x2 = cx + w * 0.5f;
                float y1 = cy - h * 0.5f, y2 = cy + h * 0.5f;
                if (x1 < -0.2f || x2 > 1.2f || y1 < -0.2f || y2 > 1.2f) continue;
                float visX = std::max(0.0f, std::min(1.0f, x2) - std::max(0.0f, x1));
                float visY = std::max(0.0f, std::min(1.0f, y2) - std::max(0.0f, y1));
                if ((visX * visY) / std::max(1e-6f, w * h) < 0.60f) continue;
                if (!extractNormalizedPatch(gray, gw, gh,
                                            std::max(0.0f, x1), std::max(0.0f, y1),
                                            std::min(1.0f, x2), std::min(1.0f, y2), candVec)) continue;
                float ncc = dotVec(candVec, g_track.tmpl);
                if (ncc > bestScore) {
                    bestScore = ncc;
                    bestCx = cx;
                    bestCy = cy;
                    bestScale = sc;
                }
            }
        }
    }

    // Fine refinement around best coarse location
    float fw = lastW * bestScale;
    float fh = lastH * bestScale;
    float fineCx = bestCx, fineCy = bestCy;
    for (float dy = -0.015f; dy <= 0.015f + 1e-5f; dy += 0.005f) {
        for (float dx = -0.015f; dx <= 0.015f + 1e-5f; dx += 0.005f) {
            float cx = fineCx + dx;
            float cy = fineCy + dy;
            float x1 = std::max(0.0f, cx - fw * 0.5f), x2 = std::min(1.0f, cx + fw * 0.5f);
            float y1 = std::max(0.0f, cy - fh * 0.5f), y2 = std::min(1.0f, cy + fh * 0.5f);
            if (!extractNormalizedPatch(gray, gw, gh, x1, y1, x2, y2, candVec)) continue;
            float ncc = dotVec(candVec, g_track.tmpl);
            if (ncc > bestScore) {
                bestScore = ncc;
                bestCx = cx;
                bestCy = cy;
            }
        }
    }

    float bx1 = std::clamp(bestCx - fw * 0.5f, 0.0f, 1.0f);
    float by1 = std::clamp(bestCy - fh * 0.5f, 0.0f, 1.0f);
    float bx2 = std::clamp(bestCx + fw * 0.5f, 0.0f, 1.0f);
    float by2 = std::clamp(bestCy + fh * 0.5f, 0.0f, 1.0f);

    std::vector<float> candHist;
    float histScore = -1.0f;
    if (bx2 > bx1 && by2 > by1 && extractChromaHist(rgba, width, height, bx1, by1, bx2, by2, candHist)) {
        histScore = dotVec(candHist, g_track.initHist);
    }
    env->ReleaseByteArrayElements(rgbaArray, rgbaPtr, JNI_ABORT);

    float area = (bx2 - bx1) * (by2 - by1);
    float jump = std::hypot(0.5f * (bx1 + bx2) - lastCx, 0.5f * (by1 + by2) - lastCy);
    if (area <= 1e-5f || jump > 0.20f ||
        bestScore < 0.38f || (histScore < 0.32f && bestScore < 0.50f)) {
        return nullptr;
    }

    g_track.lastX1 = bx1;
    g_track.lastY1 = by1;
    g_track.lastX2 = bx2;
    g_track.lastY2 = by2;

    jfloatArray out = env->NewFloatArray(4);
    float coords[4] = {bx1, by1, bx2, by2};
    env->SetFloatArrayRegion(out, 0, 4, coords);
    return out;
}

JNIEXPORT void JNICALL
Java_com_pointguide_android_NativeEngine_nativeCaptureReference(
    JNIEnv* env, jobject /*thiz*/, jbyteArray rgbaArray, jint width, jint height,
    jfloat x1, jfloat y1, jfloat x2, jfloat y2
) {
    if (!rgbaArray || width <= 0 || height <= 0) return;
    jbyte* rgbaPtr = env->GetByteArrayElements(rgbaArray, nullptr);
    if (!rgbaPtr) return;
    const auto* rgba = reinterpret_cast<const uint8_t*>(rgbaPtr);

    int gw = std::min(width, 160);
    int gh = std::max(2, (height * gw) / width);
    std::vector<uint8_t> gray;
    buildGrayFrame(rgba, width, height, gw, gh, gray);

    std::lock_guard<std::mutex> lock(g_trackMutex);
    g_track.hasRef = false;
    if (extractNormalizedPatch(gray, gw, gh, x1, y1, x2, y2, g_track.refTmpl) &&
        extractChromaHist(rgba, width, height, x1, y1, x2, y2, g_track.refHist)) {
        g_track.refArea = std::max(1e-6f, (x2 - x1) * (y2 - y1));
        g_track.hasRef = true;
    }
    env->ReleaseByteArrayElements(rgbaArray, rgbaPtr, JNI_ABORT);
}

JNIEXPORT jboolean JNICALL
Java_com_pointguide_android_NativeEngine_nativeAppearanceMatches(
    JNIEnv* env, jobject /*thiz*/, jbyteArray rgbaArray, jint width, jint height,
    jfloat x1, jfloat y1, jfloat x2, jfloat y2
) {
    if (!rgbaArray || width <= 0 || height <= 0) return JNI_FALSE;
    std::lock_guard<std::mutex> lock(g_trackMutex);
    if (!g_track.hasRef) return JNI_FALSE;

    jbyte* rgbaPtr = env->GetByteArrayElements(rgbaArray, nullptr);
    if (!rgbaPtr) return JNI_FALSE;
    const auto* rgba = reinterpret_cast<const uint8_t*>(rgbaPtr);

    int gw = std::min(width, 160);
    int gh = std::max(2, (height * gw) / width);
    std::vector<uint8_t> gray;
    buildGrayFrame(rgba, width, height, gw, gh, gray);

    std::vector<float> tmpl, hist;
    bool ok = extractNormalizedPatch(gray, gw, gh, x1, y1, x2, y2, tmpl) &&
              extractChromaHist(rgba, width, height, x1, y1, x2, y2, hist);
    env->ReleaseByteArrayElements(rgbaArray, rgbaPtr, JNI_ABORT);
    if (!ok) return JNI_FALSE;

    float ncc = dotVec(tmpl, g_track.refTmpl);
    float hcorr = dotVec(hist, g_track.refHist);
    return (hcorr >= 0.42f || (ncc >= 0.42f && hcorr >= 0.25f)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jfloat JNICALL
Java_com_pointguide_android_NativeEngine_nativeAppearanceScore(
    JNIEnv* env, jobject /*thiz*/, jbyteArray rgbaArray, jint width, jint height,
    jfloat x1, jfloat y1, jfloat x2, jfloat y2
) {
    if (!rgbaArray || width <= 0 || height <= 0) return 0.0f;
    std::lock_guard<std::mutex> lock(g_trackMutex);
    if (!g_track.hasRef) return 0.5f;

    jbyte* rgbaPtr = env->GetByteArrayElements(rgbaArray, nullptr);
    if (!rgbaPtr) return 0.0f;
    const auto* rgba = reinterpret_cast<const uint8_t*>(rgbaPtr);

    int gw = std::min(width, 160);
    int gh = std::max(2, (height * gw) / width);
    std::vector<uint8_t> gray;
    buildGrayFrame(rgba, width, height, gw, gh, gray);

    std::vector<float> tmpl, hist;
    bool ok = extractNormalizedPatch(gray, gw, gh, x1, y1, x2, y2, tmpl) &&
              extractChromaHist(rgba, width, height, x1, y1, x2, y2, hist);
    env->ReleaseByteArrayElements(rgbaArray, rgbaPtr, JNI_ABORT);
    if (!ok) return 0.0f;

    float ncc = std::max(0.0f, dotVec(tmpl, g_track.refTmpl));
    float hcorr = std::max(0.0f, dotVec(hist, g_track.refHist));
    return std::clamp(0.72f * hcorr + 0.28f * ncc, 0.0f, 1.0f);
}

JNIEXPORT void JNICALL
Java_com_pointguide_android_NativeEngine_nativeYuv420ToRgba(
    JNIEnv* env, jobject /*thiz*/,
    jobject yBuf, jint yRowStride,
    jobject uBuf, jobject vBuf, jint uvRowStride, jint uvPixelStride,
    jint width, jint height, jint rotationDeg, jbyteArray outRgba, jint sampleStep
) {
    auto* yPtr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(yBuf));
    auto* uPtr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(uBuf));
    auto* vPtr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(vBuf));
    if (!yPtr || !uPtr || !vPtr || !outRgba || width <= 0 || height <= 0 ||
        sampleStep <= 0 || yRowStride <= 0 || uvRowStride <= 0 || uvPixelStride <= 0) return;
    const int sw = 1 + (width - 1) / sampleStep;
    const int sh = 1 + (height - 1) / sampleStep;
    const int lastX = (sw - 1) * sampleStep;
    const int lastY = (sh - 1) * sampleStep;
    const jlong lastLuma = static_cast<jlong>(lastY) * yRowStride + lastX;
    const jlong lastChroma = static_cast<jlong>(lastY / 2) * uvRowStride
                           + static_cast<jlong>(lastX / 2) * uvPixelStride;
    if (static_cast<jlong>(sw) * sh > env->GetArrayLength(outRgba) / 4 ||
        lastLuma >= env->GetDirectBufferCapacity(yBuf) ||
        lastChroma >= env->GetDirectBufferCapacity(uBuf) ||
        lastChroma >= env->GetDirectBufferCapacity(vBuf)) return;
    jbyte* dstPtr = env->GetByteArrayElements(outRgba, nullptr);
    if (!dstPtr) return;
    auto* dst = reinterpret_cast<uint8_t*>(dstPtr);

    const int outW = (rotationDeg == 90 || rotationDeg == 270) ? sh : sw;
    const int outH = (rotationDeg == 90 || rotationDeg == 270) ? sw : sh;

    for (int dy = 0; dy < outH; ++dy) {
        for (int dx = 0; dx < outW; ++dx) {
            int sx = dx, sy = dy;
            if (rotationDeg == 90) {
                sx = dy;
                sy = sh - 1 - dx;
            } else if (rotationDeg == 180) {
                sx = sw - 1 - dx;
                sy = sh - 1 - dy;
            } else if (rotationDeg == 270) {
                sx = sw - 1 - dy;
                sy = dx;
            }
            sx *= sampleStep;
            sy *= sampleStep;
            int Y = yPtr[sy * yRowStride + sx] & 0xFF;
            int uvIdx = (sy >> 1) * uvRowStride + (sx >> 1) * uvPixelStride;
            int U = (uPtr[uvIdx] & 0xFF) - 128;
            int V = (vPtr[uvIdx] & 0xFF) - 128;

            int C = Y - 16;
            if (C < 0) C = 0;
            int R = (298 * C + 409 * V + 128) >> 8;
            int G = (298 * C - 100 * U - 208 * V + 128) >> 8;
            int B = (298 * C + 516 * U + 128) >> 8;

            uint8_t* p = dst + (dy * outW + dx) * 4;
            p[0] = static_cast<uint8_t>(std::clamp(R, 0, 255));
            p[1] = static_cast<uint8_t>(std::clamp(G, 0, 255));
            p[2] = static_cast<uint8_t>(std::clamp(B, 0, 255));
            p[3] = 255;
        }
    }
    env->ReleaseByteArrayElements(outRgba, dstPtr, 0);
}

JNIEXPORT void JNICALL
Java_com_pointguide_android_NativeEngine_nativeRelease(JNIEnv* /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> netLock(g_netMutex);
    g_net.clear();
    g_netReady = false;
    std::lock_guard<std::mutex> trackLock(g_trackMutex);
    g_track = TrackerState{};
}

} // extern "C"
