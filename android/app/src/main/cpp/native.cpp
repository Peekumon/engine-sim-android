#include <jni.h>
#include <oboe/Oboe.h>
#include <atomic>
#include <chrono>
#include <thread>
#include "engine_host.h"

static EngineHost *host;
static std::atomic<bool> running{false}, ignition{false}, starter{false};
static std::atomic<float> throttle{0};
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
        host->sim->startFrame(1 / 60.0);
        while (host->sim->simulateStep()) {}
        host->sim->endFrame();
        rpm = (int)host->engine->getRpm();
        next += std::chrono::microseconds(16667);
        auto now = std::chrono::steady_clock::now();
        if (next < now) next = now;  // slow phone: don't pile up frames
        std::this_thread::sleep_until(next);
    }
}

#define JNI(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_enginesim_MainActivity_##name

JNI(void, start)(JNIEnv *env, jobject, jshortArray ir) {
    if (running) return;
    if (!host) {
        std::vector<int16_t> data(env->GetArrayLength(ir));
        env->GetShortArrayRegion(ir, 0, data.size(), data.data());
        host = new EngineHost;
        host->load(data, 8000);  // simulation Hz: lower = less CPU
    }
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
JNI(void, controls)(JNIEnv *, jobject, jboolean ign, jboolean start, jfloat t) {
    ignition = ign; starter = start; throttle = t;
}
JNI(jint, rpm)(JNIEnv *, jobject) { return rpm; }
