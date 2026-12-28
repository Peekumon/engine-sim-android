#include <jni.h>
#include <oboe/Oboe.h>
#include <atomic>
#include <chrono>
#include <thread>
#include <mutex>
#include <fstream>
#include <unistd.h>
#include "../../../../../scripting/include/compiler.h"  // piranha has a compiler.h too
#include "piston_engine_simulator.h"
#include "units.h"

struct Host { Engine *engine; Vehicle *vehicle; Transmission *transmission; PistonEngineSimulator *sim; };
static Host *host;
static std::atomic<bool> running{false}, ignition{false}, starter{false};
static std::atomic<float> throttle{0}, clutch{0}, brake{0};
static std::atomic<int> gear{-1};
static std::thread simThread;
static std::shared_ptr<oboe::AudioStream> stream;
static std::mutex frame;

static std::vector<int16_t> wav(const std::string &path) {
    std::ifstream f(path, std::ios::binary);
    char id[4]; uint32_t size = 0;
    f.seekg(12);
    while (f.read(id, 4) && f.read((char *)&size, 4)) {
        if (std::string(id, 4) == "data") {
            std::vector<int16_t> d(size / 2);
            f.read((char *)d.data(), d.size() * 2);
            return d;
        }
        f.seekg(size + (size & 1), std::ios::cur);
    }
    return {};
}

struct Audio : oboe::AudioStreamDataCallback {
    oboe::DataCallbackResult onAudioReady(oboe::AudioStream *, void *data, int32_t n) override {
        host->sim->readAudioOutput(n, static_cast<int16_t *>(data));
        return oboe::DataCallbackResult::Continue;
    }
} audio;

static void loop() {
    auto next = std::chrono::steady_clock::now();
    while (running) {
        {
            std::lock_guard<std::mutex> lock(frame);
            host->engine->getIgnitionModule()->m_enabled = ignition;
            host->sim->m_starterMotor.m_enabled = starter;
            host->engine->setSpeedControl(throttle);
            host->transmission->setClutchPressure(1 - clutch);
            if (gear != host->transmission->getGear()) host->transmission->changeGear(gear);
            host->sim->startFrame(1 / 60.0);
            while (host->sim->simulateStep()) {}
            host->sim->endFrame();
        }
        next += std::chrono::microseconds(16667);
        auto now = std::chrono::steady_clock::now();
        if (next < now) next = now;
        std::this_thread::sleep_until(next);
    }
}

#define JNI(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_enginesim_MainActivity_##name

// dir holds assets/ and es/. Returns the engine name, or "!" plus the compiler's errors.
JNI(jstring, load)(JNIEnv *env, jobject, jstring jdir, jint simHz) {
    const char *c = env->GetStringUTFChars(jdir, nullptr);
    std::string dir = c;
    env->ReleaseStringUTFChars(jdir, c);
    chdir((dir + "/assets").c_str());
    *es_script::Compiler::output() = es_script::Compiler::Output();
    es_script::Compiler compiler;
    compiler.initialize();
    es_script::Compiler::Output out;
    if (compiler.compile((dir + "/assets/main.mr").c_str())) out = compiler.execute();
    compiler.destroy();
    if (!out.engine) {
        std::ifstream log("error_log.log");
        std::string text((std::istreambuf_iterator<char>(log)), {});
        return env->NewStringUTF(("!" + text.substr(0, 600)).c_str());
    }
    if (!out.vehicle) {
        Vehicle::Parameters v{units::mass(1597, units::kg), 0.25, 3.3, 3.42, units::distance(10, units::inch), 500};
        out.vehicle = new Vehicle; out.vehicle->initialize(v);
    }
    if (!out.transmission) {
        static const double ratios[] = {2.97, 2.07, 1.43, 1.00, 0.84, 0.56};
        out.transmission = new Transmission;
        out.transmission->initialize({6, ratios, units::torque(1000, units::ft_lb)});
    }
    auto *sim = static_cast<PistonEngineSimulator *>(out.engine->createSimulator(out.vehicle, out.transmission));
    out.engine->calculateDisplacement();
    sim->setSimulationFrequency(simHz > 0 ? simHz : out.engine->getSimulationFrequency());
    auto audioParams = sim->synthesizer().getAudioParameters();
    audioParams.inputSampleNoise = (float)out.engine->getInitialJitter();
    audioParams.airNoise = (float)out.engine->getInitialNoise();
    audioParams.dF_F_mix = (float)out.engine->getInitialHighFrequencyGain();
    sim->synthesizer().setAudioParameters(audioParams);
    for (int i = 0; i < out.engine->getExhaustSystemCount(); ++i) {
        ImpulseResponse *r = out.engine->getExhaustSystem(i)->getImpulseResponse();
        std::vector<int16_t> d = wav(r->getFilename());
        if (d.empty()) d = {32767};
        sim->synthesizer().initializeImpulseResponse(d.data(), (unsigned)d.size(), r->getVolume(), i);
    }
    host = new Host{out.engine, out.vehicle, out.transmission, sim};  // old engine stays allocated
    return env->NewStringUTF(out.engine->getName().c_str());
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
// 0 rpm, 1 m/s, 2 gear, 3 kPa intake, 4 redline, 5 litres, 6 cylinders; then 8 per cylinder
JNI(void, state)(JNIEnv *env, jobject, jfloatArray out) {
    if (!host) return;
    float v[8 + 16 * 8] = {};
    std::lock_guard<std::mutex> lock(frame);
    Engine *e = host->engine;
    const int n = std::min(e->getCylinderCount(), 16);
    v[0] = (float)e->getRpm();
    v[1] = (float)std::abs(host->vehicle->getSpeed());
    v[2] = (float)host->transmission->getGear();
    v[3] = (float)(e->getIntake(0)->m_system.pressure() / 1000);
    v[4] = (float)units::toRpm(e->getRedline());
    v[5] = (float)(e->getDisplacement() / units::volume(1, units::L));
    v[6] = (float)n;
    for (int i = 0; i < n; ++i) {
        float *c = v + 8 + 8 * i;
        Piston *p = e->getPiston(i);
        ConnectingRod *rod = e->getConnectingRod(i);
        CylinderBank *bank = p->getCylinderBank();
        Crankshaft *crank = rod->getCrankshaft();
        CylinderHead *head = e->getHead(bank->getIndex());
        double x, y;
        rod->m_body.localToWorld(0, rod->getBigEndLocal(), &x, &y);
        const double reach = bank->getDeckHeight(), ox = crank->getPosX(), oy = crank->getPosY();
        c[0] = (float)bank->getAngle();
        c[1] = (float)((p->m_body.p_x - ox) / reach); c[2] = (float)((p->m_body.p_y - oy) / reach);
        c[3] = (float)((x - ox) / reach); c[4] = (float)((y - oy) / reach);
        c[5] = (float)(head->intakeValveLift(p->getCylinderIndex()) / units::distance(1, units::mm));
        c[6] = (float)(head->exhaustValveLift(p->getCylinderIndex()) / units::distance(1, units::mm));
        c[7] = (float)(e->getChamber(i)->m_system.pressure() / 1000);
    }
    env->SetFloatArrayRegion(out, 0, 8 + 16 * 8, v);
}
