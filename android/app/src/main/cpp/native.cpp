#include <jni.h>
#include <oboe/Oboe.h>
#include <atomic>
#include <chrono>
#include <thread>
#include "engine_host.h"

static EngineHost *host;
static std::atomic<bool> running{false}, ignition{false}, starter{false};
static std::atomic<float> throttle{0}, clutch{0}, brake{0};
static std::atomic<float> speed{0}, angle{0};
static std::atomic<int> gear{-1};
static std::atomic<float> trace[128];
static std::atomic<int> rpm{0};
static std::thread simThread;
static std::shared_ptr<oboe::AudioStream> stream;

struct Audio : oboe::AudioStreamDataCallback {
    oboe::DataCallbackResult onAudioReady(oboe::AudioStream *, void *data, int32_t n) override {
        host->sim->readAudioOutput(n, static_cast<int16_t *>(data));
        return oboe::DataCallbackResult::Continue;
    }
} audio;

static void loop() {
    auto next = std::chrono::steady_clock::now();
    while (running) {
        host->engine->getIgnitionModule()->m_enabled = ignition;
        host->sim->m_starterMotor.m_enabled = starter;
        host->engine->setSpeedControl(throttle);
        host->transmission->setClutchPressure(1 - clutch);
        if (gear != host->transmission->getGear()) host->transmission->changeGear(gear);
        host->vehicle->setRollingResistance(200 + 8000 * brake);
        host->sim->startFrame(1 / 60.0);
        while (host->sim->simulateStep()) {
            double a = std::fmod(-host->engine->getCrankshaft(0)->m_body.theta, 12.5663706);
            if (a < 0) a += 12.5663706;
            trace[(int)(a / 12.5663706 * 128) & 127] = (float)(host->engine->getChamber(0)->m_system.pressure() / 1000);
        }
        host->sim->endFrame();
        rpm = (int)host->engine->getRpm();
        speed = (float)std::abs(host->vehicle->getSpeed());
        angle = (float)std::fmod(host->engine->getCrankshaft(0)->m_body.theta, 6.2831853);
        next += std::chrono::microseconds(16667);
        auto now = std::chrono::steady_clock::now();
        if (next < now) next = now;  // slow phone: don't pile up frames
        std::this_thread::sleep_until(next);
    }
}

#define JNI(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_enginesim_MainActivity_##name

JNI(void, load)(JNIEnv *env, jobject, jfloatArray cfg, jshortArray ir) {
    float c[7];
    env->GetFloatArrayRegion(cfg, 0, 7, c);
    std::vector<int16_t> data(env->GetArrayLength(ir));
    env->GetShortArrayRegion(ir, 0, data.size(), data.data());
    host = new EngineHost;  // the previous engine is left allocated
    host->load(data, 8000, c);
}
JNI(void, start)(JNIEnv *, jobject) {
    if (running || !host) return;
    running = true;
    host->sim->startAudioRenderingThread();
    simThread = std::thread(loop);
    oboe::AudioStreamBuilder b;
    b.setFormat(oboe::AudioFormat::I16)->setChannelCount(1)->setSampleRate(44100)
        ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Medium)
        ->setPerformanceMode(oboe::PerformanceMode::LowLatency)->setDataCallback(&audio);
    if (b.openStream(stream) == oboe::Result::OK) stream->requestStart();
}
JNI(void, stop)(JNIEnv *, jobject) {
    if (!running) return;
    if (stream) { stream->stop(); stream->close(); stream.reset(); }
    running = false;
    simThread.join();
    host->sim->endAudioRenderingThread();
}
JNI(void, controls)(JNIEnv *, jobject, jboolean ign, jboolean start, jfloat t, jfloat cl, jfloat br, jint g) {
    ignition = ign; starter = start; throttle = t; clutch = cl; brake = br; gear = g;
}
JNI(void, state)(JNIEnv *env, jobject, jfloatArray out) {
    float v[133] = {(float)rpm, speed, angle};
    if (host) {
        double a = std::fmod(-host->engine->getCrankshaft(0)->m_body.theta, 12.5663706);
        v[3] = (float)(a < 0 ? a + 12.5663706 : a);
        v[4] = (float)(host->engine->getIntake(0)->m_system.pressure() / 1000);
    }
    for (int i = 0; i < 128; ++i) v[5 + i] = trace[i];
    env->SetFloatArrayRegion(out, 0, 133, v);
}
