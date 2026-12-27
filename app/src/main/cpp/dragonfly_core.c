#include <android/bitmap.h>
#include <jni.h>
#include <math.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#define GRID_COLS 12
#define GRID_ROWS 8
#define GRID_SIZE (GRID_COLS * GRID_ROWS)
#define GRID_MAX_COLS 24
#define GRID_MAX_ROWS 16
#define GRID_MAX_SIZE (GRID_MAX_COLS * GRID_MAX_ROWS)

enum {
    MOD_ESTMD_ONOFF    = 1 << 0,
    MOD_FINE_GRID_24X16 = 1 << 1,
    MOD_LGMD_BILATERAL = 1 << 2,
    MOD_LGMD_BIOPHYS   = 1 << 3
};
#define RAD_TO_DEG 57.29577951308232f
#define DEG_TO_RAD 0.017453292519943295f

#define CAM_W 240
#define CAM_H 150
#define MAX_LUT_DIM 800

#define PANO_W 1440
#define PANO_H 480
#define PANO_PIX (PANO_W * PANO_H)
#define PANO_FW 480
#define PANO_FH 300

enum {
    FLAG_USE_UV       = 1 << 0,
    FLAG_USE_MOSAIC   = 1 << 1,
    FLAG_USE_MOTION   = 1 << 2,
    FLAG_USE_OCELLI   = 1 << 3,
    FLAG_USE_LPTC_FFI = 1 << 4,
    FLAG_USE_LGMD     = 1 << 5,
    FLAG_USE_NIGHTRED = 1 << 6
};

#if defined(__GNUC__) || defined(__clang__)
#define CACHE_ALIGN64 __attribute__((aligned(64)))
#define LIKELY(x) __builtin_expect(!!(x), 1)
#define UNLIKELY(x) __builtin_expect(!!(x), 0)
#define RESTRICT __restrict__
#else
#define CACHE_ALIGN64
#define LIKELY(x) (x)
#define UNLIKELY(x) (x)
#define RESTRICT
#endif

typedef struct {
    float gx, gy, gz, gyroMag;
    float mx, my, mz, magNorm;
    float ax, ay, az, accMag;
    float yaw, pitch, roll;
    int32_t gyroCount;
    int32_t magCount;
    int32_t accCount;
    int32_t rotCount;
    int64_t lastTsMs;
} ImuState;

typedef struct {
    float lumaDiffThresh;
    int32_t stmdMinHits;
    float stmdMinScore;
    float stmdFfiHoldScore;
    int32_t lgmdMinHits;
    int32_t lgmdMinGrowth;
    int32_t lgmdFfiHoldHits;
    int32_t lgmdFfiHoldGrowth;
    int32_t lgmdStreakReq;
    float gyroFfiThresh;
    float accFfiThresh;
    float uvFeatherPx;
} DetectorParams;

typedef struct {
    int32_t resPreset;     // 0=240x150, 1=360x640, 2=480x800
    int32_t mosaicStep;    // 1=crisp, 2..6=ommatidia block
    float gridAlpha;       // 0.0..1.0 legacy ommatidia grid lines
    float dorsalTint;      // 0.0..1.0 legacy dorsal/ventral spectral tint
    float sharpenAmt;      // 0.0..1.5 legacy 5-tap unsharp mask
    float lumaGain;        // 0.5..2.0 brightness multiplier
    float contrast;        // 0.5..2.0 tone contrast around 128
    int32_t ocelliHorizon; // 0=OFF, 1=ON dashed horizon & reticle
} VideoConfig;

typedef struct {
    int outW;
    int outH;
    int lutW;
    int lutH;
    int srcW;
    int srcH;
    int yStride;
    int uvStride;
    int uvPixStride;
    int rotDeg;
    int xYOff[MAX_LUT_DIM];
    int xUvOff[MAX_LUT_DIM];
    int yYOff[MAX_LUT_DIM];
    int yUvOff[MAX_LUT_DIM];
} CamLutCache;

static ImuState g_imu = {0};
static int32_t CACHE_ALIGN64 g_prev_hits[GRID_MAX_SIZE] = {0};
static int32_t g_prev_baseline = 0;
static uint8_t CACHE_ALIGN64 g_lgmd_streak[GRID_MAX_SIZE] = {0};
static uint8_t CACHE_ALIGN64 g_cam_luma_buf_a[CAM_W * CAM_H] = {0};
static uint8_t CACHE_ALIGN64 g_cam_luma_buf_b[CAM_W * CAM_H] = {0};
static uint8_t CACHE_ALIGN64 g_cam_on_buf_a[CAM_W * CAM_H] = {0};
static uint8_t CACHE_ALIGN64 g_cam_on_buf_b[CAM_W * CAM_H] = {0};
static uint8_t CACHE_ALIGN64 g_cam_off_buf_a[CAM_W * CAM_H] = {0};
static uint8_t CACHE_ALIGN64 g_cam_off_buf_b[CAM_W * CAM_H] = {0};
static uint8_t* g_cam_prev_luma = g_cam_luma_buf_a;
static uint8_t* g_cam_next_luma = g_cam_luma_buf_b;
static uint8_t* g_cam_prev_on = g_cam_on_buf_a;
static uint8_t* g_cam_next_on = g_cam_on_buf_b;
static uint8_t* g_cam_prev_off = g_cam_off_buf_a;
static uint8_t* g_cam_next_off = g_cam_off_buf_b;
static int32_t g_cam_has_prev = 0;
static int32_t g_detector_modules = MOD_ESTMD_ONOFF | MOD_FINE_GRID_24X16 | MOD_LGMD_BILATERAL;
static float g_cam_prev_mean_luma = 128.0f;
static uint8_t CACHE_ALIGN64 g_cam_motion_mask[CAM_W * CAM_H] = {0};
static float CACHE_ALIGN64 g_bio_e[GRID_MAX_SIZE] = {0};
static float CACHE_ALIGN64 g_bio_i_prev1[GRID_MAX_SIZE] = {0};
static float CACHE_ALIGN64 g_bio_i_prev2[GRID_MAX_SIZE] = {0};
static float CACHE_ALIGN64 g_bio_s[GRID_MAX_SIZE] = {0};
static uint8_t CACHE_ALIGN64 g_bio_refrac[GRID_MAX_SIZE] = {0};
static float g_bio_ffi_prev = 0.0f;
static int64_t g_bio_last_mono_ns = 0;
static float g_bio_last_dt_ms = 33.0f;
static CamLutCache g_cam_lut_cache = {0};
static CamLutCache g_motion_lut_cache = {0};
static CamLutCache g_pano_lut_cache = {0};
static pthread_mutex_t g_state_lock = PTHREAD_MUTEX_INITIALIZER;

static DetectorParams g_params = {
    32.0f, // lumaDiffThresh
    3,     // stmdMinHits
    4.0f,  // stmdMinScore
    7.0f,  // stmdFfiHoldScore
    6,     // lgmdMinHits
    4,     // lgmdMinGrowth
    11,    // lgmdFfiHoldHits
    6,     // lgmdFfiHoldGrowth
    2,     // lgmdStreakReq
    0.25f, // gyroFfiThresh
    1.05f, // accFfiThresh
    16.0f  // uvFeatherPx
};

static VideoConfig g_video_cfg = {
    1,     // resPreset (360x640 crisp portrait)
    1,     // mosaicStep (1 = full pixel detail)
    0.22f, // gridAlpha
    0.55f, // dorsalTint
    0.45f, // sharpenAmt
    1.05f, // lumaGain
    1.08f, // contrast
    1      // ocelliHorizon
};

// Native 360 Panorama Accumulators (allocated lazily)
static float* g_pano_r = NULL;
static float* g_pano_g = NULL;
static float* g_pano_b = NULL;
static float* g_pano_w = NULL;
static uint8_t* g_pano_tmp_r = NULL;
static uint8_t* g_pano_tmp_g = NULL;
static uint8_t* g_pano_tmp_b = NULL;
static uint8_t* g_pano_tmp_rgb = NULL;
static uint8_t g_deg_covered[360] = {0};
static int32_t g_pano_frames = 0;
static pthread_mutex_t g_pano_lock = PTHREAD_MUTEX_INITIALIZER;

static inline float clampf(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

static inline uint8_t clamp_u8(float v) {
    if (v <= 0.0f) return 0;
    if (v >= 255.0f) return 255;
    return (uint8_t)v;
}

static inline float fast_sigmoid(float x) {
    // Rational S-curve approximation avoiding per-pixel sqrtf() latency
    float ax = fabsf(x);
    return 0.5f + 0.5f * (x / (1.0f + ax * (0.25f + 0.75f * ax)));
}

static inline int wrap_pano_x(int x) {
    int m = x % PANO_W;
    return m < 0 ? m + PANO_W : m;
}

static inline uint32_t pack_rgba8888(float r, float g, float b) {
    return (0xFFu << 24)
         | ((uint32_t)clamp_u8(b) << 16)
         | ((uint32_t)clamp_u8(g) << 8)
         | (uint32_t)clamp_u8(r);
}

static bool validate_yuv_planes(
        JNIEnv* env, jobject yBuf, jobject uBuf, jobject vBuf,
        jint srcW, jint srcH, jint yStride, jint uvStride, jint uvPixStride,
        const uint8_t** outY, const uint8_t** outU, const uint8_t** outV) {
    if (UNLIKELY(!yBuf || !uBuf || !vBuf || srcW < 2 || srcH < 2 ||
                 yStride < srcW || uvStride < 1 || uvPixStride < 1)) {
        return false;
    }
    const uint8_t* yPtr = (const uint8_t*)(*env)->GetDirectBufferAddress(env, yBuf);
    const uint8_t* uPtr = (const uint8_t*)(*env)->GetDirectBufferAddress(env, uBuf);
    const uint8_t* vPtr = (const uint8_t*)(*env)->GetDirectBufferAddress(env, vBuf);
    if (UNLIKELY(!yPtr || !uPtr || !vPtr)) return false;

    jlong yCap = (*env)->GetDirectBufferCapacity(env, yBuf);
    jlong uCap = (*env)->GetDirectBufferCapacity(env, uBuf);
    jlong vCap = (*env)->GetDirectBufferCapacity(env, vBuf);
    jlong minY = (jlong)(srcH - 1) * yStride + srcW;
    jlong minUv = (jlong)((srcH - 1) >> 1) * uvStride + ((srcW - 1) >> 1) * uvPixStride + 1;
    if (UNLIKELY(yCap < minY || uCap < minUv || vCap < minUv)) return false;

    *outY = yPtr;
    *outU = uPtr;
    *outV = vPtr;
    return true;
}

static bool lock_rgba8888_bitmap(
        JNIEnv* env, jobject bitmap, AndroidBitmapInfo* info,
        uint32_t** outPixels, int* outStridePx, int reqW, int reqH) {
    if (UNLIKELY(!bitmap)) return false;
    void* pixels = NULL;
    if (UNLIKELY(AndroidBitmap_getInfo(env, bitmap, info) < 0)) return false;
    if (UNLIKELY(info->format != ANDROID_BITMAP_FORMAT_RGBA_8888)) return false;
    if (UNLIKELY(info->width == 0 || info->height == 0)) return false;
    if (reqW > 0 && (int)info->width != reqW) return false;
    if (reqH > 0 && (int)info->height != reqH) return false;
    if (UNLIKELY(AndroidBitmap_lockPixels(env, bitmap, &pixels) < 0 || !pixels)) return false;
    *outPixels = (uint32_t*)pixels;
    *outStridePx = (int)(info->stride / sizeof(uint32_t));
    return true;
}

static bool ensure_pano_buffers(void) {
    if (LIKELY(g_pano_r && g_pano_g && g_pano_b && g_pano_w &&
               g_pano_tmp_r && g_pano_tmp_g && g_pano_tmp_b && g_pano_tmp_rgb)) {
        return true;
    }
    if (!g_pano_r) g_pano_r = (float*)calloc(PANO_PIX, sizeof(float));
    if (!g_pano_g) g_pano_g = (float*)calloc(PANO_PIX, sizeof(float));
    if (!g_pano_b) g_pano_b = (float*)calloc(PANO_PIX, sizeof(float));
    if (!g_pano_w) g_pano_w = (float*)calloc(PANO_PIX, sizeof(float));
    if (!g_pano_tmp_r) g_pano_tmp_r = (uint8_t*)malloc(PANO_FW * PANO_FH);
    if (!g_pano_tmp_g) g_pano_tmp_g = (uint8_t*)malloc(PANO_FW * PANO_FH);
    if (!g_pano_tmp_b) g_pano_tmp_b = (uint8_t*)malloc(PANO_FW * PANO_FH);
    if (!g_pano_tmp_rgb) g_pano_tmp_rgb = (uint8_t*)malloc((size_t)PANO_PIX * 3u);
    return (g_pano_r && g_pano_g && g_pano_b && g_pano_w &&
            g_pano_tmp_r && g_pano_tmp_g && g_pano_tmp_b && g_pano_tmp_rgb);
}

static void process_motion_grid_locked(
        const int32_t* RESTRICT hits, int32_t gridCols, int32_t gridRows,
        const ImuState* RESTRICT imu, const DetectorParams* RESTRICT params,
        int32_t useLptcFfi, int32_t useLgmd, int32_t modLgmdBilateral,
        int32_t modLgmdBiophys, int32_t* RESTRICT out) {
    int32_t gridSize = gridCols * gridRows;
    if (gridSize > GRID_MAX_SIZE) gridSize = GRID_MAX_SIZE;

    if (!useLgmd || !useLptcFfi) {
        memset(g_lgmd_streak, 0, sizeof(g_lgmd_streak));
    }

    int32_t stmdMinH = params->stmdMinHits > 0 ? params->stmdMinHits : 1;
    int32_t sorted[GRID_MAX_SIZE];
    int32_t activeCells = 0;
    for (int i = 0; i < gridSize; i++) {
        int32_t h = hits[i];
        sorted[i] = h;
        if (h >= stmdMinH) activeCells++;
    }
    for (int i = 1; i < gridSize; i++) {
        int32_t key = sorted[i];
        int j = i - 1;
        while (j >= 0 && sorted[j] > key) {
            sorted[j + 1] = sorted[j];
            j--;
        }
        sorted[j + 1] = key;
    }

    int32_t globalBaseline = sorted[(int)(gridSize * 0.55f)];
    float activeFrac = (float)activeCells / (float)gridSize;
    int32_t imuMotionHigh = (imu->gyroMag > params->gyroFfiThresh) || (imu->accMag > params->accFfiThresh);
    int32_t wideFieldMotion = (activeFrac > 0.28f) || (globalBaseline >= stmdMinH);
    int32_t ffiHold = (useLptcFfi && (imuMotionHigh || wideFieldMotion)) ? 1 : 0;

    int32_t stmdIdx[4] = {-1, -1, -1, -1};
    float stmdScore[4] = {0};
    int32_t stmdCount = 0;
    float minScoreReq = ffiHold ? params->stmdFfiHoldScore : params->stmdMinScore;

    for (int i = 0; i < gridSize; i++) {
        int32_t raw = hits[i];
        if (raw < stmdMinH) continue;

        float score = (float)raw;
        if (useLptcFfi) {
            int gx = i % gridCols;
            int gy = i / gridCols;
            int hotNeighbors = 0;
            float thresh = (float)raw * 0.65f;
            if (gx > 0 && (float)hits[i - 1] >= thresh) hotNeighbors++;
            if (gx < gridCols - 1 && (float)hits[i + 1] >= thresh) hotNeighbors++;
            if (gy > 0 && (float)hits[i - gridCols] >= thresh) hotNeighbors++;
            if (gy < gridRows - 1 && (float)hits[i + gridCols] >= thresh) hotNeighbors++;

            float netScore = (float)raw - (float)globalBaseline * 1.1f;
            score = (hotNeighbors >= 3) ? (netScore * 0.35f) : netScore;
            if (score < minScoreReq) continue;
        }

        for (int k = 0; k < 4; k++) {
            if (k >= stmdCount || score > stmdScore[k]) {
                for (int m = 3; m > k; m--) {
                    stmdIdx[m] = stmdIdx[m - 1];
                    stmdScore[m] = stmdScore[m - 1];
                }
                stmdIdx[k] = i;
                stmdScore[k] = score;
                if (stmdCount < 4) stmdCount++;
                break;
            }
        }
    }

    int32_t lgmdIdx[2] = {-1, -1};
    int32_t lgmdScore[2] = {0};
    int32_t lgmdCount = 0;

    if (useLgmd && modLgmdBiophys) {
        struct timespec tsNow;
        float dtMs = 33.0f;
        if (clock_gettime(CLOCK_MONOTONIC, &tsNow) == 0) {
            int64_t nowNs = (int64_t)tsNow.tv_sec * 1000000000LL + (int64_t)tsNow.tv_nsec;
            if (g_bio_last_mono_ns > 0) {
                float rawDt = (float)(nowNs - g_bio_last_mono_ns) * 1e-6f;
                dtMs = clampf(rawDt, 8.0f, 100.0f);
            }
            g_bio_last_mono_ns = nowNs;
        }
        g_bio_last_dt_ms = dtMs;
        const float decayE = expf(-dtMs / 12.33f);
        const float decayI = expf(-dtMs / 55.00f);
        const float decayS = expf(-dtMs / 22.20f);
        float pCur[GRID_MAX_SIZE];
        float iCur[GRID_MAX_SIZE];
        float pSum = 0.0f;
        for (int i = 0; i < gridSize; i++) {
            float p = clampf((float)hits[i] / 40.0f, 0.0f, 1.0f);
            pCur[i] = p;
            pSum += p;
            g_bio_e[i] = g_bio_e[i] * decayE + p;
            iCur[i] = g_bio_i_prev1[i] * decayI + p;
        }
        float pMean = pSum / (float)(gridSize > 0 ? gridSize : 1);
        float ffiHoldVal = (useLptcFfi && (ffiHold || g_bio_ffi_prev >= 0.05f)) ? g_bio_ffi_prev : 0.0f;
        g_bio_ffi_prev = pMean;

        for (int i = 0; i < gridSize; i++) {
            if (g_bio_refrac[i] > 0) {
                g_bio_refrac[i]--;
                g_bio_s[i] *= decayS;
                continue;
            }
            int gx = i % gridCols;
            int gy = i / gridCols;
            float inh1 = 0.0f, inh2 = 0.0f;
            for (int dy = -2; dy <= 2; dy++) {
                int ny = gy + dy;
                if (ny < 0 || ny >= gridRows) continue;
                for (int dx = -2; dx <= 2; dx++) {
                    if (dx == 0 && dy == 0) continue;
                    int nx = gx + dx;
                    if (nx < 0 || nx >= gridCols) continue;
                    int ni = ny * gridCols + nx;
                    int dist = (abs(dx) > abs(dy)) ? abs(dx) : abs(dy);
                    if (dist == 1) inh1 += g_bio_i_prev1[ni];
                    else inh2 += g_bio_i_prev2[ni];
                }
            }
            float inhibition = (inh1 / 8.0f) * 1.70f + (inh2 / 16.0f) * 0.70f + ffiHoldVal * 0.5f;
            float net = g_bio_e[i] - inhibition;
            if (net >= 0.08f) {
                g_bio_s[i] = net;
                g_bio_refrac[i] = 1;
                int score = (int32_t)lroundf(net * 100.0f);
                for (int k = 0; k < 2; k++) {
                    if (k >= lgmdCount || score > lgmdScore[k]) {
                        if (k == 0 && lgmdCount > 0) {
                            lgmdIdx[1] = lgmdIdx[0];
                            lgmdScore[1] = lgmdScore[0];
                        }
                        lgmdIdx[k] = i;
                        lgmdScore[k] = score;
                        if (lgmdCount < 2) lgmdCount++;
                        break;
                    }
                }
            } else {
                g_bio_s[i] *= decayS;
            }
        }
        memcpy(g_bio_i_prev2, g_bio_i_prev1, (size_t)gridSize * sizeof(float));
        memcpy(g_bio_i_prev1, iCur, (size_t)gridSize * sizeof(float));
    } else if (useLgmd) {
        int32_t baseGrowth = globalBaseline - g_prev_baseline;
        if (baseGrowth < 0) baseGrowth = 0;

        int32_t minHit = ffiHold ? params->lgmdFfiHoldHits : params->lgmdMinHits;
        int32_t minGrowth = ffiHold ? params->lgmdFfiHoldGrowth : params->lgmdMinGrowth;
        int32_t streakReq = params->lgmdStreakReq > 0 ? params->lgmdStreakReq : 1;

        for (int i = 0; i < gridSize; i++) {
            int32_t growth = hits[i] - g_prev_hits[i];
            if (!useLptcFfi) {
                if (hits[i] >= 8 && growth >= 5) {
                    for (int k = 0; k < 2; k++) {
                        if (k >= lgmdCount || growth > lgmdScore[k]) {
                            if (k == 0 && lgmdCount > 0) {
                                lgmdIdx[1] = lgmdIdx[0];
                                lgmdScore[1] = lgmdScore[0];
                            }
                            lgmdIdx[k] = i;
                            lgmdScore[k] = growth;
                            if (lgmdCount < 2) lgmdCount++;
                            break;
                        }
                    }
                }
                continue;
            }

            int32_t netHit = hits[i] - globalBaseline;
            int32_t netGrowth = growth - baseGrowth;

            bool bilateralOk = true;
            if (modLgmdBilateral && netHit >= minHit && netGrowth >= minGrowth) {
                int gx = i % gridCols;
                int gy = i / gridCols;
                int expandingNbrs = 0;
                int halfMinHit = minHit >> 1;
                if (gx > 0 && hits[i - 1] >= halfMinHit && (hits[i - 1] - g_prev_hits[i - 1]) > 0) expandingNbrs++;
                if (gx < gridCols - 1 && hits[i + 1] >= halfMinHit && (hits[i + 1] - g_prev_hits[i + 1]) > 0) expandingNbrs++;
                if (gy > 0 && hits[i - gridCols] >= halfMinHit && (hits[i - gridCols] - g_prev_hits[i - gridCols]) > 0) expandingNbrs++;
                if (gy < gridRows - 1 && hits[i + gridCols] >= halfMinHit && (hits[i + gridCols] - g_prev_hits[i + gridCols]) > 0) expandingNbrs++;
                bilateralOk = (expandingNbrs >= 1);
            }

            if (netHit >= minHit && netGrowth >= minGrowth && bilateralOk) {
                if (g_lgmd_streak[i] < 10) g_lgmd_streak[i]++;
                int32_t reqStreak = ffiHold ? (streakReq + 1) : streakReq;
                if (g_lgmd_streak[i] >= reqStreak) {
                    for (int k = 0; k < 2; k++) {
                        if (k >= lgmdCount || netGrowth > lgmdScore[k]) {
                            if (k == 0 && lgmdCount > 0) {
                                lgmdIdx[1] = lgmdIdx[0];
                                lgmdScore[1] = lgmdScore[0];
                            }
                            lgmdIdx[k] = i;
                            lgmdScore[k] = netGrowth;
                            if (lgmdCount < 2) lgmdCount++;
                            break;
                        }
                    }
                }
            } else {
                g_lgmd_streak[i] = 0;
            }
        }
    }

    memcpy(g_prev_hits, hits, (size_t)gridSize * sizeof(int32_t));
    g_prev_baseline = globalBaseline;

    out[0] = ffiHold;
    out[1] = stmdCount;
    out[2] = lgmdCount;
    for (int k = 0; k < 4; k++) {
        out[3 + k * 2] = stmdIdx[k];
        out[4 + k * 2] = (int32_t)stmdScore[k];
    }
    for (int k = 0; k < 2; k++) {
        out[11 + k * 2] = lgmdIdx[k];
        out[12 + k * 2] = lgmdScore[k];
    }
}

JNIEXPORT void JNICALL
Java_com_meganevra_dragonfly_MainActivity_nativeUpdateGyro(
        JNIEnv* env, jobject thiz, jfloat gx, jfloat gy, jfloat gz, jlong tsMs) {
    (void)env; (void)thiz;
    float mag = sqrtf(gx * gx + gy * gy + gz * gz);
    pthread_mutex_lock(&g_state_lock);
    g_imu.gx = gx; g_imu.gy = gy; g_imu.gz = gz;
    g_imu.gyroMag = mag;
    g_imu.gyroCount++;
    g_imu.lastTsMs = (int64_t)tsMs;
    pthread_mutex_unlock(&g_state_lock);
}

JNIEXPORT void JNICALL
Java_com_meganevra_dragonfly_MainActivity_nativeUpdateMag(
        JNIEnv* env, jobject thiz, jfloat mx, jfloat my, jfloat mz, jlong tsMs) {
    (void)env; (void)thiz;
    float norm = sqrtf(mx * mx + my * my + mz * mz);
    pthread_mutex_lock(&g_state_lock);
    g_imu.mx = mx; g_imu.my = my; g_imu.mz = mz;
    g_imu.magNorm = norm;
    g_imu.magCount++;
    g_imu.lastTsMs = (int64_t)tsMs;
    pthread_mutex_unlock(&g_state_lock);
}

JNIEXPORT void JNICALL
Java_com_meganevra_dragonfly_MainActivity_nativeUpdateLinAcc(
        JNIEnv* env, jobject thiz, jfloat ax, jfloat ay, jfloat az, jlong tsMs) {
    (void)env; (void)thiz;
    float mag = sqrtf(ax * ax + ay * ay + az * az);
    pthread_mutex_lock(&g_state_lock);
    g_imu.ax = ax; g_imu.ay = ay; g_imu.az = az;
    g_imu.accMag = mag;
    g_imu.accCount++;
    g_imu.lastTsMs = (int64_t)tsMs;
    pthread_mutex_unlock(&g_state_lock);
}

JNIEXPORT void JNICALL
Java_com_meganevra_dragonfly_MainActivity_nativeUpdateRotVec(
        JNIEnv* env, jobject thiz, jfloat x, jfloat y, jfloat z, jfloat w, jlong tsMs) {
    (void)env; (void)thiz;
    float norm = sqrtf(x * x + y * y + z * z + w * w);
    if (norm > 1e-6f) {
        float inv = 1.0f / norm;
        x *= inv; y *= inv; z *= inv; w *= inv;
    }
    float R1 = 2.0f * (x * y - w * z);
    float R4 = 1.0f - 2.0f * (x * x + z * z);
    float R6 = 2.0f * (x * z - w * y);
    float R7 = 2.0f * (y * z + w * x);
    float R8 = 1.0f - 2.0f * (x * x + y * y);

    float azimuthRad = atan2f(R1, R4);
    float pitchRad = asinf(clampf(-R7, -1.0f, 1.0f));
    float rollRad = atan2f(-R6, R8);
    float yawDeg = fmodf(azimuthRad * RAD_TO_DEG + 360.0f, 360.0f);
    float pitchDeg = clampf(pitchRad * RAD_TO_DEG, -85.0f, 85.0f);
    float rollDeg = clampf(rollRad * RAD_TO_DEG, -85.0f, 85.0f);

    pthread_mutex_lock(&g_state_lock);
    g_imu.yaw = yawDeg;
    g_imu.pitch = pitchDeg;
    g_imu.roll = rollDeg;
    g_imu.rotCount++;
    g_imu.lastTsMs = (int64_t)tsMs;
    pthread_mutex_unlock(&g_state_lock);
}

JNIEXPORT void JNICALL
Java_com_meganevra_dragonfly_MainActivity_nativeUpdateAccPitchRoll(
        JNIEnv* env, jobject thiz, jfloat pitchDeg, jfloat rollDeg, jlong tsMs) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_state_lock);
    if (g_imu.rotCount == 0) {
        g_imu.pitch = clampf(pitchDeg, -85.0f, 85.0f);
        g_imu.roll = clampf(rollDeg, -85.0f, 85.0f);
        g_imu.lastTsMs = (int64_t)tsMs;
    }
    pthread_mutex_unlock(&g_state_lock);
}

JNIEXPORT jstring JNICALL
Java_com_meganevra_dragonfly_MainActivity_nativeGetImuJson(JNIEnv* env, jobject thiz) {
    (void)thiz;
    pthread_mutex_lock(&g_state_lock);
    ImuState snapshot = g_imu;
    pthread_mutex_unlock(&g_state_lock);

    char buf[512];
    snprintf(
        buf, sizeof(buf),
        "{\"gx\":%.4f,\"gy\":%.4f,\"gz\":%.4f,\"gyroMag\":%.4f,"
        "\"mx\":%.2f,\"my\":%.2f,\"mz\":%.2f,\"magNorm\":%.2f,"
        "\"ax\":%.3f,\"ay\":%.3f,\"az\":%.3f,\"accMag\":%.3f,"
        "\"yaw\":%.2f,\"pitch\":%.2f,\"roll\":%.2f,"
        "\"gyroCount\":%d,\"magCount\":%d,\"accCount\":%d,\"rotCount\":%d,\"ts\":%lld}",
        snapshot.gx, snapshot.gy, snapshot.gz, snapshot.gyroMag,
        snapshot.mx, snapshot.my, snapshot.mz, snapshot.magNorm,
        snapshot.ax, snapshot.ay, snapshot.az, snapshot.accMag,
        snapshot.yaw, snapshot.pitch, snapshot.roll,
        snapshot.gyroCount, snapshot.magCount, snapshot.accCount, snapshot.rotCount,
        (long long)snapshot.lastTsMs
    );
    return (*env)->NewStringUTF(env, buf);
}

JNIEXPORT jintArray JNICALL
Java_com_meganevra_dragonfly_MainActivity_nativeProcessMotionGrid(
        JNIEnv* env, jobject thiz, jintArray cellHits96, jint useLptcFfi, jint useLgmd) {
    (void)thiz;
    jint hits[GRID_SIZE];
    jint out[15] = {0};

    if (cellHits96 && (*env)->GetArrayLength(env, cellHits96) >= GRID_SIZE) {
        (*env)->GetIntArrayRegion(env, cellHits96, 0, GRID_SIZE, hits);
        pthread_mutex_lock(&g_state_lock);
        ImuState imuSnap = g_imu;
        DetectorParams paramsSnap = g_params;
        process_motion_grid_locked(hits, GRID_COLS, GRID_ROWS, &imuSnap, &paramsSnap, useLptcFfi, useLgmd, (g_detector_modules & MOD_LGMD_BILATERAL) != 0, (g_detector_modules & MOD_LGMD_BIOPHYS) != 0, out);
        pthread_mutex_unlock(&g_state_lock);
    }

    jintArray res = (*env)->NewIntArray(env, 15);
    if (res != NULL) (*env)->SetIntArrayRegion(env, res, 0, 15, out);
    return res;
}

JNIEXPORT void JNICALL
Java_com_meganevra_dragonfly_MainActivity_nativeResetMotionGrid(JNIEnv* env, jobject thiz) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_state_lock);
    memset(g_prev_hits, 0, sizeof(g_prev_hits));
    memset(g_lgmd_streak, 0, sizeof(g_lgmd_streak));
    memset(g_bio_e, 0, sizeof(g_bio_e));
    memset(g_bio_i_prev1, 0, sizeof(g_bio_i_prev1));
    memset(g_bio_i_prev2, 0, sizeof(g_bio_i_prev2));
    memset(g_bio_s, 0, sizeof(g_bio_s));
    memset(g_bio_refrac, 0, sizeof(g_bio_refrac));
    g_bio_ffi_prev = 0.0f;
    g_bio_last_mono_ns = 0;
    g_bio_last_dt_ms = 33.0f;
    g_prev_baseline = 0;
    g_cam_has_prev = 0;
    g_cam_prev_mean_luma = 128.0f;
    g_cam_prev_luma = g_cam_luma_buf_a;
    g_cam_next_luma = g_cam_luma_buf_b;
    g_cam_prev_on = g_cam_on_buf_a;
    g_cam_next_on = g_cam_on_buf_b;
    g_cam_prev_off = g_cam_off_buf_a;
    g_cam_next_off = g_cam_off_buf_b;
    pthread_mutex_unlock(&g_state_lock);
}

// =========================================================================
// STAGE 2: Zero-WebView Native CameraX YUV -> C -> Bitmap + C 360 Panorama
// =========================================================================

static inline void apply_dragonfly_spectral(
        float r, float g, float b, float dorsalWeight, int useUv,
        float* RESTRICT nr, float* RESTRICT ng, float* RESTRICT nb) {
    float vr = r * 1.06f;
    float vg = g * 1.20f;
    float vb = b * 0.86f;
    if (!useUv || dorsalWeight <= 0.005f) {
        *nr = vr;
        *ng = vg;
        *nb = vb;
        return;
    }
    float lum = 0.299f * r + 0.587f * g + 0.114f * b;
    float uvOpp = clampf((b - 0.5f * (r + g)) * 1.45f, -36.0f, 85.0f);
    float preyContrast = 0.72f + 0.42f * fast_sigmoid((lum - 110.0f) * (1.0f / 28.0f));
    float dr = clampf((lum * 0.58f + r * 0.25f - uvOpp * 0.20f) * preyContrast, 0.0f, 255.0f);
    float dg = clampf((lum * 0.68f + g * 0.25f + uvOpp * 0.12f) * preyContrast, 0.0f, 255.0f);
    float db = clampf((lum * 0.85f + b * 0.30f + uvOpp * 0.65f) * preyContrast, 0.0f, 255.0f);

    float w = clampf(dorsalWeight, 0.0f, 1.0f);
    float vw = 1.0f - w;
    *nr = dr * w + vr * vw;
    *ng = dg * w + vg * vw;
    *nb = db * w + vb * vw;
}

JNIEXPORT void JNICALL
Java_com_meganevra_dragonfly_MainActivity_nativeSetDetectorParams(
        JNIEnv* env, jobject thiz, jfloatArray params12) {
    (void)thiz;
    if (!params12 || (*env)->GetArrayLength(env, params12) < 12) return;
    jfloat buf[12];
    (*env)->GetFloatArrayRegion(env, params12, 0, 12, buf);

    DetectorParams next;
    next.lumaDiffThresh = clampf(buf[0], 8.0f, 90.0f);
    next.stmdMinHits = (int32_t)clampf(buf[1], 1.0f, 20.0f);
    next.stmdMinScore = clampf(buf[2], 1.0f, 30.0f);
    next.stmdFfiHoldScore = clampf(buf[3], 1.0f, 35.0f);
    next.lgmdMinHits = (int32_t)clampf(buf[4], 2.0f, 35.0f);
    next.lgmdMinGrowth = (int32_t)clampf(buf[5], 1.0f, 25.0f);
    next.lgmdFfiHoldHits = (int32_t)clampf(buf[6], 3.0f, 40.0f);
    next.lgmdFfiHoldGrowth = (int32_t)clampf(buf[7], 1.0f, 30.0f);
    next.lgmdStreakReq = (int32_t)clampf(buf[8], 1.0f, 6.0f);
    next.gyroFfiThresh = clampf(buf[9], 0.05f, 2.0f);
    next.accFfiThresh = clampf(buf[10], 0.2f, 5.0f);
    next.uvFeatherPx = clampf(buf[11], 1.0f, 48.0f);

    pthread_mutex_lock(&g_state_lock);
    g_params = next;
    pthread_mutex_unlock(&g_state_lock);
}

JNIEXPORT jfloatArray JNICALL
Java_com_meganevra_dragonfly_MainActivity_nativeGetDetectorParams(JNIEnv* env, jobject thiz) {
    (void)thiz;
    pthread_mutex_lock(&g_state_lock);
    DetectorParams snap = g_params;
    pthread_mutex_unlock(&g_state_lock);

    jfloat buf[12] = {
        snap.lumaDiffThresh,
        (float)snap.stmdMinHits,
        snap.stmdMinScore,
        snap.stmdFfiHoldScore,
        (float)snap.lgmdMinHits,
        (float)snap.lgmdMinGrowth,
        (float)snap.lgmdFfiHoldHits,
        (float)snap.lgmdFfiHoldGrowth,
        (float)snap.lgmdStreakReq,
        snap.gyroFfiThresh,
        snap.accFfiThresh,
        snap.uvFeatherPx
    };
    jfloatArray res = (*env)->NewFloatArray(env, 12);
    if (res) (*env)->SetFloatArrayRegion(env, res, 0, 12, buf);
    return res;
}

JNIEXPORT void JNICALL
Java_com_meganevra_dragonfly_MainActivity_nativeSetDetectorModules(
        JNIEnv* env, jobject thiz, jint mask) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_state_lock);
    int32_t prevMask = g_detector_modules;
    int32_t nextMask = (int32_t)(mask & 0x7F); // reserve bits 16(vSTMD-F), 32(AGC), 64(LPLC2)
    g_detector_modules = nextMask;
    if (((prevMask & MOD_FINE_GRID_24X16) != (nextMask & MOD_FINE_GRID_24X16)) || ((prevMask & MOD_LGMD_BIOPHYS) != (nextMask & MOD_LGMD_BIOPHYS))) {
        memset(g_bio_e, 0, sizeof(g_bio_e));
        memset(g_bio_i_prev1, 0, sizeof(g_bio_i_prev1));
        memset(g_bio_i_prev2, 0, sizeof(g_bio_i_prev2));
        memset(g_bio_s, 0, sizeof(g_bio_s));
        memset(g_bio_refrac, 0, sizeof(g_bio_refrac));
        g_bio_ffi_prev = 0.0f;
        g_bio_last_mono_ns = 0;
        g_bio_last_dt_ms = 33.0f;
        memset(g_prev_hits, 0, sizeof(g_prev_hits));
        memset(g_lgmd_streak, 0, sizeof(g_lgmd_streak));
        g_prev_baseline = 0;
    }
    if ((prevMask & MOD_ESTMD_ONOFF) != (nextMask & MOD_ESTMD_ONOFF)) {
        memset(g_cam_on_buf_a, 0, sizeof(g_cam_on_buf_a));
        memset(g_cam_on_buf_b, 0, sizeof(g_cam_on_buf_b));
        memset(g_cam_off_buf_a, 0, sizeof(g_cam_off_buf_a));
        memset(g_cam_off_buf_b, 0, sizeof(g_cam_off_buf_b));
    }
    pthread_mutex_unlock(&g_state_lock);
}

JNIEXPORT jint JNICALL
Java_com_meganevra_dragonfly_MainActivity_nativeGetDetectorModules(JNIEnv* env, jobject thiz) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_state_lock);
    jint m = (jint)g_detector_modules;
    pthread_mutex_unlock(&g_state_lock);
    return m;
}


static inline void apply_legacy_tone_and_sharpen(
        float* r, float* g, float* b,
        float yC, float yAvg4,
        float lumaGain, float contrast, float sharpenAmt) {
    float detail = (yC - yAvg4) * sharpenAmt;
    float rr = (*r + detail) * lumaGain;
    float gg = (*g + detail) * lumaGain;
    float bb = (*b + detail) * lumaGain;
    if (fabsf(contrast - 1.0f) > 0.01f) {
        rr = (rr - 128.0f) * contrast + 128.0f;
        gg = (gg - 128.0f) * contrast + 128.0f;
        bb = (bb - 128.0f) * contrast + 128.0f;
    }
    *r = clampf(rr, 0.0f, 255.0f);
    *g = clampf(gg, 0.0f, 255.0f);
    *b = clampf(bb, 0.0f, 255.0f);
}

static inline void apply_legacy_spectral_tint(
        float r, float g, float b,
        float dorsalW, float dorsalTint, int useUv,
        float* RESTRICT nr, float* RESTRICT ng, float* RESTRICT nb) {
    if (dorsalTint <= 0.01f) {
        *nr = r;
        *ng = g;
        *nb = b;
        return;
    }
    float sr, sg, sb;
    apply_dragonfly_spectral(r, g, b, dorsalW, useUv, &sr, &sg, &sb);
    float t = clampf(dorsalTint, 0.0f, 1.0f);
    float it = 1.0f - t;
    *nr = sr * t + r * it;
    *ng = sg * t + g * it;
    *nb = sb * t + b * it;
}

static void apply_ommatidia_grid_rgba(
        uint32_t* argb, int stridePx, int outW, int outH, int step, float gridAlpha) {
    if (gridAlpha <= 0.02f) return;
    int cell = (step >= 3) ? step : 16;
    float keep = 1.0f - clampf(gridAlpha, 0.0f, 0.85f);
    for (int y = 0; y < outH; y++) {
        bool isRowLine = (y % cell) == 0;
        uint32_t* row = argb + y * stridePx;
        if (isRowLine) {
            for (int x = 0; x < outW; x++) {
                uint32_t c = row[x];
                uint32_t r = (uint32_t)(((c) & 0xFFu) * keep);
                uint32_t g = (uint32_t)(((c >> 8) & 0xFFu) * keep);
                uint32_t b = (uint32_t)(((c >> 16) & 0xFFu) * keep);
                row[x] = 0xFF000000u | (b << 16) | (g << 8) | r;
            }
        } else {
            for (int x = 0; x < outW; x += cell) {
                uint32_t c = row[x];
                uint32_t r = (uint32_t)(((c) & 0xFFu) * keep);
                uint32_t g = (uint32_t)(((c >> 8) & 0xFFu) * keep);
                uint32_t b = (uint32_t)(((c >> 16) & 0xFFu) * keep);
                row[x] = 0xFF000000u | (b << 16) | (g << 8) | r;
            }
        }
    }
}

static void draw_ocelli_horizon_rgba(
        uint32_t* argb, int stridePx, int outW, int outH,
        float horizonY, float sinR, float cosR, bool nightRed) {
    uint32_t lineCol = nightRed ? 0xFF4444FFu : 0xFFF8BD38u; // ABGR: #38bdf8 cyan or red
    float halfW = (float)outW * 0.5f;
    float tanR = (fabsf(cosR) > 0.1f) ? (sinR / cosR) : 0.0f;
    for (int x = 0; x < outW; x++) {
        if (((x / 10) & 1) == 1) continue; // dashed line
        int y = (int)lroundf(horizonY + ((float)x - halfW) * tanR);
        if (y >= 1 && y < outH - 1) {
            argb[y * stridePx + x] = lineCol;
            argb[(y + 1) * stridePx + x] = lineCol;
        }
    }
    int cx = outW / 2;
    int cy = (int)lroundf(horizonY);
    if (cy >= 8 && cy < outH - 8 && cx >= 8 && cx < outW - 8) {
        for (int a = 0; a < 24; a++) {
            float ang = (float)a * (6.2831853f / 24.0f);
            int px = cx + (int)lroundf(cosf(ang) * 7.0f);
            int py = cy + (int)lroundf(sinf(ang) * 7.0f);
            if (px >= 0 && px < outW && py >= 0 && py < outH) {
                argb[py * stridePx + px] = lineCol;
            }
        }
    }
}

JNIEXPORT void JNICALL
Java_com_meganevra_dragonfly_MainActivity_nativeSetVideoConfig(
        JNIEnv* env, jobject thiz, jfloatArray cfg8) {
    (void)thiz;
    if (!cfg8 || (*env)->GetArrayLength(env, cfg8) < 8) return;
    jfloat buf[8];
    (*env)->GetFloatArrayRegion(env, cfg8, 0, 8, buf);

    VideoConfig next;
    next.resPreset = (int32_t)clampf(buf[0], 0.0f, 2.0f);
    next.mosaicStep = (int32_t)clampf(buf[1], 1.0f, 6.0f);
    next.gridAlpha = clampf(buf[2], 0.0f, 1.0f);
    next.dorsalTint = clampf(buf[3], 0.0f, 1.0f);
    next.sharpenAmt = clampf(buf[4], 0.0f, 1.5f);
    next.lumaGain = clampf(buf[5], 0.5f, 2.0f);
    next.contrast = clampf(buf[6], 0.5f, 2.0f);
    next.ocelliHorizon = (int32_t)clampf(buf[7], 0.0f, 1.0f);

    pthread_mutex_lock(&g_state_lock);
    g_video_cfg = next;
    pthread_mutex_unlock(&g_state_lock);
}

JNIEXPORT jfloatArray JNICALL
Java_com_meganevra_dragonfly_MainActivity_nativeGetVideoConfig(JNIEnv* env, jobject thiz) {
    (void)thiz;
    pthread_mutex_lock(&g_state_lock);
    VideoConfig snap = g_video_cfg;
    pthread_mutex_unlock(&g_state_lock);

    jfloat buf[8] = {
        (float)snap.resPreset,
        (float)snap.mosaicStep,
        snap.gridAlpha,
        snap.dorsalTint,
        snap.sharpenAmt,
        snap.lumaGain,
        snap.contrast,
        (float)snap.ocelliHorizon
    };
    jfloatArray res = (*env)->NewFloatArray(env, 8);
    if (res) (*env)->SetFloatArrayRegion(env, res, 0, 8, buf);
    return res;
}

static inline void build_yuv_luts(
        int srcW, int srcH, int yStride, int uvStride, int uvPixStride,
        int rotDeg, int outW, int outH,
        int* RESTRICT xYOff, int* RESTRICT xUvOff,
        int* RESTRICT yYOff, int* RESTRICT yUvOff) {
    const float invOutW = (outW > 1) ? (1.0f / (float)(outW - 1)) : 0.0f;
    const float invOutH = (outH > 1) ? (1.0f / (float)(outH - 1)) : 0.0f;
    const float fSrcW1 = (float)(srcW - 1);
    const float fSrcH1 = (float)(srcH - 1);

    if (rotDeg == 90 || rotDeg == 270) {
        for (int x = 0; x < outW; x++) {
            float u = (float)x * invOutW;
            float sv = (rotDeg == 90) ? (1.0f - u) : u;
            int sy = (int)(sv * fSrcH1);
            if (sy < 0) sy = 0; else if (sy >= srcH) sy = srcH - 1;
            xYOff[x] = sy * yStride;
            xUvOff[x] = (sy >> 1) * uvStride;
        }
        for (int y = 0; y < outH; y++) {
            float v = (float)y * invOutH;
            float su = (rotDeg == 90) ? v : (1.0f - v);
            int sx = (int)(su * fSrcW1);
            if (sx < 0) sx = 0; else if (sx >= srcW) sx = srcW - 1;
            yYOff[y] = sx;
            yUvOff[y] = (sx >> 1) * uvPixStride;
        }
    } else {
        for (int x = 0; x < outW; x++) {
            float u = (float)x * invOutW;
            float su = (rotDeg == 180) ? (1.0f - u) : u;
            int sx = (int)(su * fSrcW1);
            if (sx < 0) sx = 0; else if (sx >= srcW) sx = srcW - 1;
            xYOff[x] = sx;
            xUvOff[x] = (sx >> 1) * uvPixStride;
        }
        for (int y = 0; y < outH; y++) {
            float v = (float)y * invOutH;
            float sv = (rotDeg == 180) ? (1.0f - v) : v;
            int sy = (int)(sv * fSrcH1);
            if (sy < 0) sy = 0; else if (sy >= srcH) sy = srcH - 1;
            yYOff[y] = sy * yStride;
            yUvOff[y] = (sy >> 1) * uvStride;
        }
    }
}

static inline void get_cached_cam_luts_into(
        CamLutCache* cache,
        int srcW, int srcH, int yStride, int uvStride, int uvPixStride,
        int rotDeg, int outW, int outH, int lutW, int lutH,
        int* RESTRICT xYOff, int* RESTRICT xUvOff,
        int* RESTRICT yYOff, int* RESTRICT yUvOff) {
    pthread_mutex_lock(&g_state_lock);
    bool hit = (cache->outW == outW &&
                cache->outH == outH &&
                cache->lutW == lutW &&
                cache->lutH == lutH &&
                cache->srcW == srcW &&
                cache->srcH == srcH &&
                cache->yStride == yStride &&
                cache->uvStride == uvStride &&
                cache->uvPixStride == uvPixStride &&
                cache->rotDeg == rotDeg);
    if (!hit) {
        build_yuv_luts(srcW, srcH, yStride, uvStride, uvPixStride, rotDeg, lutW, lutH,
                       cache->xYOff, cache->xUvOff,
                       cache->yYOff, cache->yUvOff);
        cache->outW = outW;
        cache->outH = outH;
        cache->lutW = lutW;
        cache->lutH = lutH;
        cache->srcW = srcW;
        cache->srcH = srcH;
        cache->yStride = yStride;
        cache->uvStride = uvStride;
        cache->uvPixStride = uvPixStride;
        cache->rotDeg = rotDeg;
    }
    memcpy(xYOff, cache->xYOff, (size_t)lutW * sizeof(int));
    if (xUvOff) memcpy(xUvOff, cache->xUvOff, (size_t)lutW * sizeof(int));
    memcpy(yYOff, cache->yYOff, (size_t)lutH * sizeof(int));
    if (yUvOff) memcpy(yUvOff, cache->yUvOff, (size_t)lutH * sizeof(int));
    pthread_mutex_unlock(&g_state_lock);
}

static inline void yuv_to_rgb_q10(
        uint8_t Y, int U, int V,
        int32_t* RESTRICT rOut, int32_t* RESTRICT gOut, int32_t* RESTRICT bOut) {
    int y10 = ((int)Y << 10) + 512;
    int r = (y10 + 1436 * V) >> 10;
    int g = (y10 - 352 * U - 731 * V) >> 10;
    int b = (y10 + 1815 * U) >> 10;
    *rOut = r < 0 ? 0 : (r > 255 ? 255 : r);
    *gOut = g < 0 ? 0 : (g > 255 ? 255 : g);
    *bOut = b < 0 ? 0 : (b > 255 ? 255 : b);
}

JNIEXPORT jintArray JNICALL
Java_com_meganevra_dragonfly_MainActivity_nativeProcessCameraYuv(
        JNIEnv* env, jobject thiz,
        jobject yBuf, jobject uBuf, jobject vBuf,
        jint srcW, jint srcH, jint yStride, jint uvStride, jint uvPixStride,
        jint rotDeg, jobject outBitmap, jint flags) {
    (void)thiz;
    jint out[17] = {0};

    const uint8_t* yPtr = NULL;
    const uint8_t* uPtr = NULL;
    const uint8_t* vPtr = NULL;
    if (UNLIKELY(!validate_yuv_planes(
            env, yBuf, uBuf, vBuf, srcW, srcH, yStride, uvStride, uvPixStride,
            &yPtr, &uPtr, &vPtr))) {
        jintArray res = (*env)->NewIntArray(env, 17);
        if (res) (*env)->SetIntArrayRegion(env, res, 0, 17, out);
        return res;
    }

    AndroidBitmapInfo info;
    uint32_t* argb = NULL;
    int stridePx = 0;
    if (UNLIKELY(!lock_rgba8888_bitmap(env, outBitmap, &info, &argb, &stridePx, 0, 0))) {
        jintArray res = (*env)->NewIntArray(env, 17);
        if (res) (*env)->SetIntArrayRegion(env, res, 0, 17, out);
        return res;
    }

    int outW = (int)info.width;
    int outH = (int)info.height;
    bool useUv = (flags & FLAG_USE_UV) != 0;
    bool useMosaic = (flags & FLAG_USE_MOSAIC) != 0;
    bool useMotion = (flags & FLAG_USE_MOTION) != 0;
    bool useOcelli = (flags & FLAG_USE_OCELLI) != 0;
    int useLptcFfi = (flags & FLAG_USE_LPTC_FFI) != 0;
    int useLgmd = (flags & FLAG_USE_LGMD) != 0;
    bool useNightRed = (flags & FLAG_USE_NIGHTRED) != 0;

    int lutW = outW <= MAX_LUT_DIM ? outW : MAX_LUT_DIM;
    int lutH = outH <= MAX_LUT_DIM ? outH : MAX_LUT_DIM;
    int xYOff[MAX_LUT_DIM], xUvOff[MAX_LUT_DIM], yYOff[MAX_LUT_DIM], yUvOff[MAX_LUT_DIM];
    get_cached_cam_luts_into(&g_cam_lut_cache, srcW, srcH, yStride, uvStride, uvPixStride, rotDeg, outW, outH,
                             lutW, lutH, xYOff, xUvOff, yYOff, yUvOff);

    pthread_mutex_lock(&g_state_lock);
    ImuState imuSnap = g_imu;
    DetectorParams paramsSnap = g_params;
    VideoConfig vCfgSnap = g_video_cfg;
    int32_t modMask = g_detector_modules;
    float prevMean = g_cam_prev_mean_luma;
    int hasPrev = g_cam_has_prev;
    const uint8_t* RESTRICT prevLumaPtr = g_cam_prev_luma;
    uint8_t* RESTRICT nextLumaPtr = g_cam_next_luma;
    const uint8_t* RESTRICT prevOnPtr = g_cam_prev_on;
    uint8_t* RESTRICT nextOnPtr = g_cam_next_on;
    const uint8_t* RESTRICT prevOffPtr = g_cam_prev_off;
    uint8_t* RESTRICT nextOffPtr = g_cam_next_off;
    pthread_mutex_unlock(&g_state_lock);

    bool modEstmdOnOff = (modMask & MOD_ESTMD_ONOFF) != 0;
    bool modFineGrid = (modMask & MOD_FINE_GRID_24X16) != 0;
    int32_t modLgmdBilateral = (modMask & MOD_LGMD_BILATERAL) != 0;
    int32_t gridCols = modFineGrid ? GRID_MAX_COLS : GRID_COLS;
    int32_t gridRows = modFineGrid ? GRID_MAX_ROWS : GRID_ROWS;

    float pitch = clampf(imuSnap.pitch, -45.0f, 45.0f);
    float roll = clampf(imuSnap.roll, -45.0f, 45.0f);
    float rollRad = useOcelli ? (-roll * DEG_TO_RAD) : 0.0f;
    float sinR = sinf(rollRad);
    float cosR = cosf(rollRad);
    float horizonY = useOcelli
        ? ((float)outH * 0.5f + (pitch / 45.0f) * ((float)outH * 0.35f))
        : ((float)outH * 0.5f);

    bool modLgmdBiophys = (modMask & MOD_LGMD_BIOPHYS) != 0;
    int32_t cellHits[GRID_MAX_SIZE] = {0};
    int32_t cellSamples[GRID_MAX_SIZE] = {0};
    int64_t lumaSum = 0;
    int32_t lumaSamples = 0;
    float diffThresh = paramsSnap.lumaDiffThresh;
    float invDiffThresh = 1.0f / (diffThresh > 1.0f ? diffThresh : 1.0f);


    // Dedicated 240x150 motion pass directly from camera Y plane (preview-resolution independent)
    if (useMotion) {
        int mxYOff[CAM_W], myYOff[CAM_H];
        get_cached_cam_luts_into(&g_motion_lut_cache, srcW, srcH, yStride, uvStride, uvPixStride,
                                 rotDeg, CAM_W, CAM_H, CAM_W, CAM_H, mxYOff, NULL, myYOff, NULL);

        float meanShift = 0.0f;
        if (hasPrev) {
            int32_t approxSum = 0;
            int32_t approxCnt = 0;
            for (int sy = 0; sy < CAM_H; sy += 10) {
                int rOff = myYOff[sy];
                for (int sx = 0; sx < CAM_W; sx += 15) {
                    approxSum += (int32_t)yPtr[rOff + mxYOff[sx]];
                    approxCnt++;
                }
            }
            if (approxCnt > 0) {
                float approxCurMean = (float)approxSum / (float)approxCnt;
                meanShift = clampf(approxCurMean - prevMean, -45.0f, 45.0f);
            }
        }

        int gxMot[CAM_W];
        for (int mx = 0; mx < CAM_W; mx++) {
            int gx = (mx * gridCols) / CAM_W;
            gxMot[mx] = gx >= gridCols ? gridCols - 1 : gx;
        }
        for (int my = 0; my < CAM_H; my++) {
            int gy = (my * gridRows) / CAM_H;
            if (gy >= gridRows) gy = gridRows - 1;
            int gyBase = gy * gridCols;
            int rOff = myYOff[my];
            int rowBase = my * CAM_W;
            for (int mx = 0; mx < CAM_W; mx++) {
                uint8_t yc = yPtr[rOff + mxYOff[mx]];
                int pIdx = rowBase + mx;
                int cellIdx = gyBase + gxMot[mx];
                cellSamples[cellIdx]++;
                lumaSum += (int64_t)yc;
                lumaSamples++;
                float sDiff = hasPrev ? (((float)yc - (float)prevLumaPtr[pIdx]) - meanShift) : 0.0f;
                uint8_t onV = (sDiff > 0.0f) ? clamp_u8(sDiff) : 0;
                uint8_t offV = (sDiff < 0.0f) ? clamp_u8(-sDiff) : 0;
                if (modEstmdOnOff) {
                    nextOnPtr[pIdx] = onV;
                    nextOffPtr[pIdx] = offV;
                }
                uint8_t hitMask = 0;
                if (hasPrev) {
                    bool hit = false;
                    if (modEstmdOnOff) {
                        float corr = ((float)onV * (float)prevOffPtr[pIdx] + (float)offV * (float)prevOnPtr[pIdx]) * invDiffThresh;
                        float absDiff = fabsf(sDiff);
                        // Require temporal polarity correlation to block single-frame uniform flicker bypass
                        hit = (absDiff > diffThresh * 0.75f && corr > diffThresh * 0.30f) ||
                              (absDiff > diffThresh * 1.65f && corr > diffThresh * 0.15f);
                    } else {
                        hit = fabsf(sDiff) > diffThresh;
                    }
                    if (hit) {
                        hitMask = 1;
                        cellHits[cellIdx]++;
                    }
                }
                g_cam_motion_mask[pIdx] = hitMask;
                nextLumaPtr[pIdx] = yc;
            }
        }
    }
    int step = useMosaic ? vCfgSnap.mosaicStep : 1;
    if (step < 1) step = 1;
    if (step > 6) step = 6;

    float invFeatherPx = 1.0f / (paramsSnap.uvFeatherPx > 1.0f ? paramsSnap.uvFeatherPx : 1.0f);
    float halfOutW = (float)outW * 0.5f;

    int colXmArr[MAX_LUT_DIM], colXpArr[MAX_LUT_DIM];
    int gxByCx[MAX_LUT_DIM];
    float xSinRByCx[MAX_LUT_DIM];
    for (int cx = 0; cx < lutW; cx++) {
        colXmArr[cx] = cx > 0 ? cx - 1 : 0;
        colXpArr[cx] = cx + 1 < lutW ? cx + 1 : lutW - 1;
        int gx = (cx * gridCols) / outW;
        gxByCx[cx] = gx >= gridCols ? gridCols - 1 : gx;
        xSinRByCx[cx] = ((float)cx - halfOutW) * sinR;
    }

    for (int oy = 0; oy < lutH; oy += step) {
        int cy = oy + (step >> 1);
        if (cy >= lutH) cy = lutH - 1;
        float rowCosR = ((float)cy - horizonY) * cosR;
        int gy = (cy * gridRows) / outH;
        if (gy >= gridRows) gy = gridRows - 1;
        int my = (cy * CAM_H) / lutH;
        if (my >= CAM_H) my = CAM_H - 1;
        int cyRowBase = my * CAM_W;

        int ym1 = cy > 0 ? cy - 1 : 0;
        int yp1 = cy + 1 < lutH ? cy + 1 : lutH - 1;
        int rowYc = yYOff[cy], rowUVc = yUvOff[cy];
        int rowYm = yYOff[ym1], rowUVm = yUvOff[ym1];
        int rowYp = yYOff[yp1], rowUVp = yUvOff[yp1];

        for (int ox = 0; ox < lutW; ox += step) {
            int cx = ox + (step >> 1);
            if (cx >= lutW) cx = lutW - 1;

            float rAvg, gAvg, bAvg, yAvg;
            float yNeighborhoodAvg = 0.0f;
            if (step > 1) {
                int xm1 = colXmArr[cx];
                int xp1 = colXpArr[cx];
                int colXc = xYOff[cx], colUVc = xUvOff[cx];
                int colXm = xYOff[xm1], colUVm = xUvOff[xm1];
                int colXp = xYOff[xp1], colUVp = xUvOff[xp1];

                int32_t sr, sg, sb;
                uint8_t yc = yPtr[rowYc + colXc];
                int uvc = rowUVc + colUVc;
                yuv_to_rgb_q10(yc, (int)uPtr[uvc] - 128, (int)vPtr[uvc] - 128, &sr, &sg, &sb);
                int32_t rSum = sr * 8, gSum = sg * 8, bSum = sb * 8, ySum = (int32_t)yc * 8;

                const int rYs[4] = {rowYm, rowYm, rowYp, rowYp};
                const int rUVs[4] = {rowUVm, rowUVm, rowUVp, rowUVp};
                const int cXs[4] = {colXm, colXp, colXm, colXp};
                const int cUVs[4] = {colUVm, colUVp, colUVm, colUVp};
                int32_t yNbrSum = 0;
                for (int t = 0; t < 4; t++) {
                    uint8_t yt = yPtr[rYs[t] + cXs[t]];
                    int uvt = rUVs[t] + cUVs[t];
                    yuv_to_rgb_q10(yt, (int)uPtr[uvt] - 128, (int)vPtr[uvt] - 128, &sr, &sg, &sb);
                    rSum += sr * 3;
                    gSum += sg * 3;
                    bSum += sb * 3;
                    ySum += (int32_t)yt * 3;
                    yNbrSum += (int32_t)yt;
                }
                rAvg = (float)rSum * 0.05f;
                gAvg = (float)gSum * 0.05f;
                bAvg = (float)bSum * 0.05f;
                yAvg = (float)ySum * 0.05f;
                yNeighborhoodAvg = (float)yNbrSum * 0.25f;
            } else {
                int colXc = xYOff[cx];
                uint8_t yc = yPtr[rowYc + colXc];
                int uvc = rowUVc + xUvOff[cx];
                int32_t sr, sg, sb;
                yuv_to_rgb_q10(yc, (int)uPtr[uvc] - 128, (int)vPtr[uvc] - 128, &sr, &sg, &sb);
                rAvg = (float)sr; gAvg = (float)sg; bAvg = (float)sb; yAvg = (float)yc;
                if (vCfgSnap.sharpenAmt > 0.02f || useMotion) {
                    int colXm = xYOff[colXmArr[cx]], colXp = xYOff[colXpArr[cx]];
                    float yNbr = (float)yPtr[rowYm + colXc] + (float)yPtr[rowYp + colXc] +
                                 (float)yPtr[rowYc + colXm] + (float)yPtr[rowYc + colXp];
                    yNeighborhoodAvg = yNbr * 0.25f;
                } else {
                    yNeighborhoodAvg = yAvg;
                }
            }

            if (vCfgSnap.sharpenAmt > 0.02f || fabsf(vCfgSnap.lumaGain - 1.0f) > 0.01f || fabsf(vCfgSnap.contrast - 1.0f) > 0.01f) {
                apply_legacy_tone_and_sharpen(&rAvg, &gAvg, &bAvg, yAvg, yNeighborhoodAvg,
                                              vCfgSnap.lumaGain, vCfgSnap.contrast, vCfgSnap.sharpenAmt);
            }

            float dorsalW = useUv
                ? fast_sigmoid(-(xSinRByCx[cx] + rowCosR) * invFeatherPx)
                : 0.0f;

            float nr, ng, nb;
            apply_legacy_spectral_tint(rAvg, gAvg, bAvg, dorsalW, vCfgSnap.dorsalTint, useUv, &nr, &ng, &nb);

            if (useMotion && hasPrev) {
                int mx = (cx * CAM_W) / lutW;
                if (mx >= CAM_W) mx = CAM_W - 1;
                if (g_cam_motion_mask[cyRowBase + mx]) {
                    nr = 255.0f; ng = 220.0f; nb = 60.0f;
                }
            }

            if (useNightRed) {
                float rMono = 0.299f * nr + 0.587f * ng + 0.114f * nb;
                nr = clampf(rMono * 1.18f, 0.0f, 255.0f);
                ng = (nr > 210.0f && nb < 80.0f) ? 65.0f : 0.0f;
                nb = 0.0f;
            }

            uint32_t packed = pack_rgba8888(nr, ng, nb);
            if (step == 3 && ox + 3 <= outW && oy + 3 <= outH) {
                uint32_t* p0 = argb + oy * stridePx + ox;
                uint32_t* p1 = p0 + stridePx;
                uint32_t* p2 = p1 + stridePx;
                p0[0] = packed; p0[1] = packed; p0[2] = packed;
                p1[0] = packed; p1[1] = packed; p1[2] = packed;
                p2[0] = packed; p2[1] = packed; p2[2] = packed;
            } else {
                for (int py = oy; py < oy + step && py < outH; py++) {
                    uint32_t* rowPtr = argb + py * stridePx;
                    for (int px = ox; px < ox + step && px < outW; px++) {
                        rowPtr[px] = packed;
                    }
                }
            }
        }
    }

    if (vCfgSnap.gridAlpha > 0.02f) {
        apply_ommatidia_grid_rgba(argb, stridePx, outW, outH, step, vCfgSnap.gridAlpha);
    }
    if (vCfgSnap.ocelliHorizon && useOcelli) {
        draw_ocelli_horizon_rgba(argb, stridePx, outW, outH, horizonY, sinR, cosR, useNightRed);
    }

    AndroidBitmap_unlockPixels(env, outBitmap);

    float newMean = (lumaSamples > 0) ? ((float)lumaSum / (float)lumaSamples) : prevMean;

    pthread_mutex_lock(&g_state_lock);
    if (useMotion) {
        if (lumaSamples > 0) {
            uint8_t* tmp = g_cam_prev_luma;
            g_cam_prev_luma = g_cam_next_luma;
            g_cam_next_luma = tmp;
            if (modEstmdOnOff) {
                uint8_t* tOn = g_cam_prev_on;
                g_cam_prev_on = g_cam_next_on;
                g_cam_next_on = tOn;
                uint8_t* tOff = g_cam_prev_off;
                g_cam_prev_off = g_cam_next_off;
                g_cam_next_off = tOff;
            }
            g_cam_prev_mean_luma = newMean;
        }
        g_cam_has_prev = 1;
        imuSnap = g_imu;
        paramsSnap = g_params;
        int32_t totalGridCells = gridCols * gridRows;
        for (int i = 0; i < totalGridCells; i++) {
            int32_t s = cellSamples[i];
            if (s > 0 && s != 90) {
                cellHits[i] = (cellHits[i] * 90 + (s >> 1)) / s;
            }
        }
        process_motion_grid_locked(cellHits, gridCols, gridRows, &imuSnap, &paramsSnap, useLptcFfi, useLgmd, modLgmdBilateral, modLgmdBiophys ? 1 : 0, out);
    }
    out[15] = (jint)lroundf(newMean);
    out[16] = (jint)gridCols;
    pthread_mutex_unlock(&g_state_lock);

    jintArray res = (*env)->NewIntArray(env, 17);
    if (res) (*env)->SetIntArrayRegion(env, res, 0, 17, out);
    return res;
}

JNIEXPORT void JNICALL
Java_com_meganevra_dragonfly_MainActivity_nativePanoReset(JNIEnv* env, jobject thiz) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_pano_lock);
    if (ensure_pano_buffers()) {
        memset(g_pano_r, 0, PANO_PIX * sizeof(float));
        memset(g_pano_g, 0, PANO_PIX * sizeof(float));
        memset(g_pano_b, 0, PANO_PIX * sizeof(float));
        memset(g_pano_w, 0, PANO_PIX * sizeof(float));
    }
    memset(g_deg_covered, 0, sizeof(g_deg_covered));
    g_pano_frames = 0;
    pthread_mutex_unlock(&g_pano_lock);
}

JNIEXPORT jint JNICALL
Java_com_meganevra_dragonfly_MainActivity_nativePanoCaptureYuvFrame(
        JNIEnv* env, jobject thiz,
        jobject yBuf, jobject uBuf, jobject vBuf,
        jint srcW, jint srcH, jint yStride, jint uvStride, jint uvPixStride,
        jint rotDeg, jfloat yawDeg, jfloat pitchDeg) {
    (void)thiz;
    const uint8_t* yPtr = NULL;
    const uint8_t* uPtr = NULL;
    const uint8_t* vPtr = NULL;
    if (UNLIKELY(!validate_yuv_planes(
            env, yBuf, uBuf, vBuf, srcW, srcH, yStride, uvStride, uvPixStride,
            &yPtr, &uPtr, &vPtr))) {
        return 0;
    }

    pthread_mutex_lock(&g_pano_lock);
    if (!ensure_pano_buffers()) {
        pthread_mutex_unlock(&g_pano_lock);
        return 0;
    }

    if (g_pano_lut_cache.outW != PANO_FW ||
        g_pano_lut_cache.outH != PANO_FH ||
        g_pano_lut_cache.srcW != srcW ||
        g_pano_lut_cache.srcH != srcH ||
        g_pano_lut_cache.yStride != yStride ||
        g_pano_lut_cache.uvStride != uvStride ||
        g_pano_lut_cache.uvPixStride != uvPixStride ||
        g_pano_lut_cache.rotDeg != rotDeg) {
        build_yuv_luts(srcW, srcH, yStride, uvStride, uvPixStride, rotDeg, PANO_FW, PANO_FH,
                       g_pano_lut_cache.xYOff, g_pano_lut_cache.xUvOff,
                       g_pano_lut_cache.yYOff, g_pano_lut_cache.yUvOff);
        g_pano_lut_cache.outW = PANO_FW;
        g_pano_lut_cache.outH = PANO_FH;
        g_pano_lut_cache.lutW = PANO_FW;
        g_pano_lut_cache.lutH = PANO_FH;
        g_pano_lut_cache.srcW = srcW;
        g_pano_lut_cache.srcH = srcH;
        g_pano_lut_cache.yStride = yStride;
        g_pano_lut_cache.uvStride = uvStride;
        g_pano_lut_cache.uvPixStride = uvPixStride;
        g_pano_lut_cache.rotDeg = rotDeg;
    }

    const int* RESTRICT xYOff = g_pano_lut_cache.xYOff;
    const int* RESTRICT xUvOff = g_pano_lut_cache.xUvOff;
    const int* RESTRICT yYOff = g_pano_lut_cache.yYOff;
    const int* RESTRICT yUvOff = g_pano_lut_cache.yUvOff;

    uint8_t* RESTRICT fr = g_pano_tmp_r;
    uint8_t* RESTRICT fg = g_pano_tmp_g;
    uint8_t* RESTRICT fb = g_pano_tmp_b;

    for (int y = 0; y < PANO_FH; y++) {
        int rY = yYOff[y], rUV = yUvOff[y];
        int rowBase = y * PANO_FW;
        for (int x = 0; x < PANO_FW; x++) {
            uint8_t Y = yPtr[rY + xYOff[x]];
            int uvc = rUV + xUvOff[x];
            int32_t sr, sg, sb;
            yuv_to_rgb_q10(Y, (int)uPtr[uvc] - 128, (int)vPtr[uvc] - 128, &sr, &sg, &sb);
            fr[rowBase + x] = (uint8_t)sr;
            fg[rowBase + x] = (uint8_t)sg;
            fb[rowBase + x] = (uint8_t)sb;
        }
    }

    int halfSpanPx = (int)lroundf((32.0f / 360.0f) * PANO_W);
    int normYaw = ((int)lroundf(yawDeg) % 360 + 360) % 360;
    int approxCenterPx = (int)lroundf(((float)normYaw / 360.0f) * PANO_W);

    int bestShiftX = 0, bestShiftY = 0;
    float bestSad = 1e9f;

    const float invPanoH1 = 1.0f / (float)(PANO_H - 1);
    const float invHalfSpan = 1.0f / (float)halfSpanPx;

    if (g_pano_frames > 0) {
        int basePxList[256];
        int sxList[256];
        int sampleCount = 0;
        for (int dx = -halfSpanPx; dx <= halfSpanPx && sampleCount < 256; dx += 4) {
            basePxList[sampleCount] = wrap_pano_x(approxCenterPx + dx);
            int sx = (int)(((float)dx * invHalfSpan * 0.5f + 0.5f) * (PANO_FW - 1));
            if (sx < 0) sx = 0; else if (sx >= PANO_FW) sx = PANO_FW - 1;
            sxList[sampleCount] = sx;
            sampleCount++;
        }

        float elevByPy[PANO_H];
        for (int py = 80; py < PANO_H - 80; py += 16) {
            elevByPy[py] = 90.0f - ((float)py * invPanoH1) * 180.0f;
        }

        // Coarse pass: +-16 px horizontally (~+-4 deg), +-8 px vertically (~+-3 deg)
        int coarseX = 0, coarseY = 0;
        for (int sdy = -8; sdy <= 8; sdy += 4) {
            float sdyDeg = ((float)sdy / (float)PANO_H) * 180.0f;
            int syByPy[PANO_H];
            for (int py = 80; py < PANO_H - 80; py += 16) {
                float v = 0.5f - ((elevByPy[py] - pitchDeg + sdyDeg) * (1.0f / 66.0f));
                syByPy[py] = (v < 0.0f || v > 1.0f) ? -1 : ((int)(v * (PANO_FH - 1)) * PANO_FW);
            }

            for (int sdx = -16; sdx <= 16; sdx += 4) {
                float sad = 0.0f;
                int overlap = 0;
                for (int s = 0; s < sampleCount; s++) {
                    int px = basePxList[s] + sdx;
                    if (px < 0) px += PANO_W; else if (px >= PANO_W) px -= PANO_W;
                    int sx = sxList[s];

                    for (int py = 80; py < PANO_H - 80; py += 16) {
                        int syRow = syByPy[py];
                        if (syRow < 0) continue;
                        int pIdx = py * PANO_W + px;
                        float pw = g_pano_w[pIdx];
                        if (pw <= 0.05f) continue;
                        int fIdx = syRow + sx;
                        float invPw = 1.0f / pw;
                        float pr = g_pano_r[pIdx] * invPw;
                        float pg = g_pano_g[pIdx] * invPw;
                        float pb = g_pano_b[pIdx] * invPw;
                        sad += fabsf(pr - (float)fr[fIdx])
                             + fabsf(pg - (float)fg[fIdx])
                             + fabsf(pb - (float)fb[fIdx]);
                        overlap++;
                    }
                }
                if (overlap > 12) {
                    float avgSad = sad / (float)overlap;
                    if (avgSad < bestSad) {
                        bestSad = avgSad;
                        coarseX = sdx;
                        coarseY = sdy;
                    }
                }
            }
        }

        bestShiftX = coarseX;
        bestShiftY = coarseY;

        // Fine 1-pixel refinement around coarse optimum
        if (bestSad < 120.0f) {
            for (int sdy = coarseY - 2; sdy <= coarseY + 2; sdy += 1) {
                float sdyDeg = ((float)sdy / (float)PANO_H) * 180.0f;
                int syByPy[PANO_H];
                for (int py = 80; py < PANO_H - 80; py += 16) {
                    float v = 0.5f - ((elevByPy[py] - pitchDeg + sdyDeg) * (1.0f / 66.0f));
                    syByPy[py] = (v < 0.0f || v > 1.0f) ? -1 : ((int)(v * (PANO_FH - 1)) * PANO_FW);
                }

                for (int sdx = coarseX - 2; sdx <= coarseX + 2; sdx += 1) {
                    float sad = 0.0f;
                    int overlap = 0;
                    for (int s = 0; s < sampleCount; s++) {
                        int px = basePxList[s] + sdx;
                        if (px < 0) px += PANO_W; else if (px >= PANO_W) px -= PANO_W;
                        int sx = sxList[s];

                        for (int py = 80; py < PANO_H - 80; py += 16) {
                            int syRow = syByPy[py];
                            if (syRow < 0) continue;
                            int pIdx = py * PANO_W + px;
                            float pw = g_pano_w[pIdx];
                            if (pw <= 0.05f) continue;
                            int fIdx = syRow + sx;
                            float invPw = 1.0f / pw;
                            float pr = g_pano_r[pIdx] * invPw;
                            float pg = g_pano_g[pIdx] * invPw;
                            float pb = g_pano_b[pIdx] * invPw;
                            sad += fabsf(pr - (float)fr[fIdx])
                                 + fabsf(pg - (float)fg[fIdx])
                                 + fabsf(pb - (float)fb[fIdx]);
                            overlap++;
                        }
                    }
                    if (overlap > 12) {
                        float avgSad = sad / (float)overlap;
                        if (avgSad < bestSad) {
                            bestSad = avgSad;
                            bestShiftX = sdx;
                            bestShiftY = sdy;
                        }
                    }
                }
            }
        }
        if (bestSad > 85.0f) {
            bestShiftX = 0;
            bestShiftY = 0;
        }
    }

    int centerPx = wrap_pano_x(approxCenterPx + bestShiftX);
    float shiftYDeg = ((float)bestShiftY / (float)(PANO_H - 1)) * 180.0f;

    int py_sy0[PANO_H];
    int py_sy1[PANO_H];
    float py_fy[PANO_H];
    float py_vWeight[PANO_H];
    for (int py = 0; py < PANO_H; py++) {
        float elevDeg = 90.0f - ((float)py * invPanoH1) * 180.0f;
        float v = 0.5f - ((elevDeg - pitchDeg + shiftYDeg) * (1.0f / 66.0f));
        if (v < 0.0f || v > 1.0f) {
            py_sy0[py] = -1;
            py_sy1[py] = -1;
            py_fy[py] = 0.0f;
            py_vWeight[py] = 0.0f;
        } else {
            float vFeather = sinf(3.1415926f * v);
            py_vWeight[py] = 0.2f + 0.8f * vFeather;
            float fyFull = v * (float)(PANO_FH - 1);
            int y0 = (int)fyFull;
            if (y0 >= PANO_FH - 1) y0 = PANO_FH - 1;
            int y1 = (y0 + 1 < PANO_FH) ? (y0 + 1) : y0;
            py_sy0[py] = y0 * PANO_FW;
            py_sy1[py] = y1 * PANO_FW;
            py_fy[py] = fyFull - (float)y0;
        }
    }

    for (int dx = -halfSpanPx; dx <= halfSpanPx; dx++) {
        int px = wrap_pano_x(centerPx + dx);
        float u = ((float)dx * invHalfSpan) * 0.5f + 0.5f;
        float fxFull = u * (float)(PANO_FW - 1);
        if (fxFull < 0.0f) fxFull = 0.0f;
        else if (fxFull > (float)(PANO_FW - 1)) fxFull = (float)(PANO_FW - 1);
        int sx0 = (int)fxFull;
        int sx1 = (sx0 + 1 < PANO_FW) ? (sx0 + 1) : sx0;
        float fx = fxFull - (float)sx0;
        float omfx = 1.0f - fx;

        float normDist = fabsf((float)dx) * invHalfSpan;
        float c = cosf(normDist * 1.5707963f);
        float c2 = c * c;
        float wHoriz = c2 * c2 + 0.005f;

        int degIdx = (px * 360) / PANO_W;
        if (degIdx >= 0 && degIdx < 360) g_deg_covered[degIdx] = 1;

        for (int py = 0; py < PANO_H; py++) {
            int sy0 = py_sy0[py];
            if (sy0 < 0) continue;
            int sy1 = py_sy1[py];
            float fy = py_fy[py];
            float omfy = 1.0f - fy;

            float w00 = omfx * omfy;
            float w10 = fx * omfy;
            float w01 = omfx * fy;
            float w11 = fx * fy;

            int i00 = sy0 + sx0;
            int i10 = sy0 + sx1;
            int i01 = sy1 + sx0;
            int i11 = sy1 + sx1;

            float rVal = (float)fr[i00] * w00 + (float)fr[i10] * w10 + (float)fr[i01] * w01 + (float)fr[i11] * w11;
            float gVal = (float)fg[i00] * w00 + (float)fg[i10] * w10 + (float)fg[i01] * w01 + (float)fg[i11] * w11;
            float bVal = (float)fb[i00] * w00 + (float)fb[i10] * w10 + (float)fb[i01] * w01 + (float)fb[i11] * w11;

            float wVert = wHoriz * py_vWeight[py];
            int pIdx = py * PANO_W + px;

            g_pano_r[pIdx] += rVal * wVert;
            g_pano_g[pIdx] += gVal * wVert;
            g_pano_b[pIdx] += bVal * wVert;
            g_pano_w[pIdx] += wVert;
        }
    }
    g_pano_frames++;

    int cov = 0;
    for (int d = 0; d < 360; d++) if (g_deg_covered[d]) cov++;
    pthread_mutex_unlock(&g_pano_lock);
    return (cov * 100) / 360;
}

JNIEXPORT jintArray JNICALL
Java_com_meganevra_dragonfly_MainActivity_nativePanoAssembleAndConvert(
        JNIEnv* env, jobject thiz, jobject outBitmap, jint applyDragonflyVision) {
    (void)thiz;
    jint stats[2] = {0, 0};

    AndroidBitmapInfo info;
    uint32_t* argb = NULL;
    int stridePx = 0;
    if (UNLIKELY(!lock_rgba8888_bitmap(env, outBitmap, &info, &argb, &stridePx, PANO_W, PANO_H))) {
        jintArray res = (*env)->NewIntArray(env, 2);
        if (res) (*env)->SetIntArrayRegion(env, res, 0, 2, stats);
        return res;
    }

    pthread_mutex_lock(&g_pano_lock);
    if (!ensure_pano_buffers()) {
        pthread_mutex_unlock(&g_pano_lock);
        AndroidBitmap_unlockPixels(env, outBitmap);
        jintArray res = (*env)->NewIntArray(env, 2);
        if (res) (*env)->SetIntArrayRegion(env, res, 0, 2, stats);
        return res;
    }

    uint8_t* RESTRICT tmpRgb = g_pano_tmp_rgb;
    memset(tmpRgb, 0, (size_t)PANO_PIX * 3u);

    for (int i = 0; i < PANO_PIX; i++) {
        float w = g_pano_w[i];
        if (w > 0.01f) {
            float invW = 1.0f / w;
            tmpRgb[i * 3] = clamp_u8(g_pano_r[i] * invW);
            tmpRgb[i * 3 + 1] = clamp_u8(g_pano_g[i] * invW);
            tmpRgb[i * 3 + 2] = clamp_u8(g_pano_b[i] * invW);
        }
    }

    // Fill horizontal column gaps using g_deg_covered
    int lastValidX = -1;
    for (int x = 0; x < PANO_W; x++) {
        int degIdx = (x * 360) / PANO_W;
        if (degIdx < 360 && g_deg_covered[degIdx]) {
            if (lastValidX >= 0 && x - lastValidX > 1 && x - lastValidX < 180) {
                int gap = x - lastValidX;
                float invGap = 1.0f / (float)gap;
                for (int gx = lastValidX + 1; gx < x; gx++) {
                    float t = (float)(gx - lastValidX) * invGap;
                    float omt = 1.0f - t;
                    for (int y = 0; y < PANO_H; y++) {
                        int li = (y * PANO_W + lastValidX) * 3;
                        int ri = (y * PANO_W + x) * 3;
                        int gi = (y * PANO_W + gx) * 3;
                        tmpRgb[gi] = clamp_u8(tmpRgb[li] * omt + tmpRgb[ri] * t);
                        tmpRgb[gi + 1] = clamp_u8(tmpRgb[li + 1] * omt + tmpRgb[ri + 1] * t);
                        tmpRgb[gi + 2] = clamp_u8(tmpRgb[li + 2] * omt + tmpRgb[ri + 2] * t);
                    }
                }
            }
            lastValidX = x;
        }
    }

    // Fill uncovered top/bottom zenith/nadir margins per column using accumulated weights
    for (int x = 0; x < PANO_W; x++) {
        int firstY = -1, lastY = -1;
        for (int y = 0; y < PANO_H; y++) {
            if (g_pano_w[y * PANO_W + x] > 0.01f) {
                if (firstY < 0) firstY = y;
                lastY = y;
            }
        }
        if (firstY > 0) {
            int fi = (firstY * PANO_W + x) * 3;
            uint8_t r0 = tmpRgb[fi], g0 = tmpRgb[fi + 1], b0 = tmpRgb[fi + 2];
            for (int y = 0; y < firstY; y++) {
                int i = (y * PANO_W + x) * 3;
                tmpRgb[i] = r0; tmpRgb[i + 1] = g0; tmpRgb[i + 2] = b0;
            }
        }
        if (lastY >= 0 && lastY < PANO_H - 1) {
            int li = (lastY * PANO_W + x) * 3;
            uint8_t r1 = tmpRgb[li], g1 = tmpRgb[li + 1], b1 = tmpRgb[li + 2];
            for (int y = lastY + 1; y < PANO_H; y++) {
                int i = (y * PANO_W + x) * 3;
                tmpRgb[i] = r1; tmpRgb[i + 1] = g1; tmpRgb[i + 2] = b1;
            }
        }
    }

    for (int y = 0; y < PANO_H; y++) {
        float dorsalW = fast_sigmoid(((float)(PANO_H / 2) - (float)y) * 0.05f);
        int srcRowOff = y * PANO_W;
        uint32_t* dstRow = argb + y * stridePx;
        for (int x = 0; x < PANO_W; x++) {
            int i = (srcRowOff + x) * 3;
            float r = tmpRgb[i], g = tmpRgb[i + 1], b = tmpRgb[i + 2];
            if (applyDragonflyVision) {
                float nr, ng, nb;
                apply_dragonfly_spectral(r, g, b, dorsalW, 1, &nr, &ng, &nb);
                r = nr; g = ng; b = nb;
            }
            dstRow[x] = pack_rgba8888(r, g, b);
        }
    }

    int cov = 0;
    for (int d = 0; d < 360; d++) if (g_deg_covered[d]) cov++;
    stats[0] = g_pano_frames;
    stats[1] = (cov * 100) / 360;
    pthread_mutex_unlock(&g_pano_lock);

    AndroidBitmap_unlockPixels(env, outBitmap);
    jintArray res = (*env)->NewIntArray(env, 2);
    if (res) (*env)->SetIntArrayRegion(env, res, 0, 2, stats);
    return res;
}
