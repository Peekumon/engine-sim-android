#include <cstdlib>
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
#include "rotary_host.h"
#include "two_stroke.h"
#include "rx100_voice.h"

struct Host { Engine *engine; Vehicle *vehicle; Transmission *transmission; PistonEngineSimulator *sim; };
static Host *host;
static std::atomic<bool> running{false}, ignition{false}, starter{false};
static std::atomic<float> throttle{0}, clutch{0}, brake{0};
static std::atomic<bool> rotaryIdle{false};
static double rolling = 0, brakeForce = 12000;
static std::atomic<int> gear{-1}, dynoRpm{0};
static std::thread simThread;
static std::shared_ptr<oboe::AudioStream> stream;
static std::mutex frame;

// Mono 16-bit samples from a 16/24/32-bit PCM or float WAV (first channel)
static std::vector<int16_t> wav(const std::string &path) {
    std::ifstream f(path, std::ios::binary);
    char id[4]; uint32_t size = 0;
    uint16_t fmt[8] = {1, 1, 0, 0, 0, 0, 2, 16};  // format, channels, rate(2), bytes/s(2), frame size, bits
    f.seekg(12);
    while (f.read(id, 4) && f.read((char *)&size, 4)) {
        const std::string tag(id, 4);
        const std::streamoff next = (std::streamoff)f.tellg() + size + (size & 1);
        if (tag == "fmt ") f.read((char *)fmt, std::min<uint32_t>(size, 16));
        if (tag == "data") {
            const int frameSize = fmt[6], bytes = fmt[7] / 8;
            if (frameSize < 1 || bytes < 2 || bytes > 4) return {};
            std::vector<int16_t> d(std::min<uint32_t>(size / frameSize, 100000));
            std::vector<char> frame(frameSize);
            for (auto &out : d) {
                if (!f.read(frame.data(), frameSize)) break;
                if (bytes == 4 && fmt[0] != 1) {
                    float x; memcpy(&x, frame.data(), 4);
                    out = (int16_t)(std::max(-1.f, std::min(1.f, x)) * 32767);
                } else memcpy(&out, frame.data() + bytes - 2, 2);  // top 16 bits
            }
            return d;
        }
        f.seekg(next);
    }
    return {};
}

static std::atomic<float> pvX[128], pvP[128];

// Pops: fuel pumped through with the spark off is lit by each cylinder's first firing after relighting
static std::atomic<uint32_t> popped{0};
static uint32_t armed = 0;
static bool charged = false, sparked = false;

static std::atomic<bool> twoStroke{false};
static TwoStroke *two = nullptr;
static RxVoice *voice = nullptr;
static bool twoCharged = false, twoSpark = false, twoArmed = false;

// the two-stroke is simulated sample by sample right in the audio callback
static void renderTwoStroke(int16_t *out, int n) {
    TwoStroke &t = *two;
    t.throttle = throttle; t.clutch = 1 - clutch; t.brake = brake; t.dynoRpm = dynoRpm;
    t.ignition = ignition; t.starter = starter; t.gear = std::min(gear.load(), (int)two->gears - 1);
    const double rpm = t.omega * 9.5493;
    if (!ignition) { twoArmed = false; if (rpm > 500 && throttle > 0.1f) twoCharged = true; }
    else if (!twoSpark && twoCharged && rpm > 300) { twoArmed = true; twoCharged = false; }
    twoSpark = ignition;
    for (int done = 0; done < n; done += 512) {
        const int block = std::min(512, n - done);
        voice->render(out + done, block, t, [&] {
            t.ignition = ignition && t.omega * 9.5493 < t.limit;
            t.step();
            if (t.firedEvent) { t.firedEvent = false; if (twoArmed) { popped |= 1u; twoArmed = false; } }
            const int bin = (int)(t.theta / 6.2831853 * 128) & 127;
            pvX[bin] = (float)(t.stroke / 2 * std::cos(t.theta) + std::sqrt(t.rod * t.rod - std::pow(t.stroke / 2 * std::sin(t.theta), 2)));
            pvP[bin] = (float)(t.p / 1000);
        });
    }
}

struct Audio : oboe::AudioStreamDataCallback {
    float low1 = 0, low2 = 0;
    oboe::DataCallbackResult onAudioReady(oboe::AudioStream *, void *data, int32_t n) override {
        int16_t *out = static_cast<int16_t *>(data);
        if (twoStroke) { renderTwoStroke(out, n); return oboe::DataCallbackResult::Continue; }
        host->sim->readAudioOutput(n, out);
        // rotary tone: the reference recording sits almost entirely between 150 and 500 Hz
        if (rotaryIdle) for (int i = 0; i < n; ++i) {
            low1 += 0.075f * (out[i] - low1); low2 += 0.075f * (low1 - low2);
            out[i] = (int16_t)std::max(-32767.f, std::min(32767.f, low2 * 1.8f));
        }
        return oboe::DataCallbackResult::Continue;
    }
} audio;

static void loop() {
    auto next = std::chrono::steady_clock::now();
    while (running) {
        {
            std::lock_guard<std::mutex> lock(frame);
            // brap: at a rotary's closed-throttle idle, exhaust carried over spoils some charges
            const bool misfire = rotaryIdle && !starter && throttle < 0.08f && host->engine->getRpm() < 2500 && std::rand() % 4 == 0;
            host->engine->getIgnitionModule()->m_enabled = ignition && !misfire;
            host->sim->m_starterMotor.m_enabled = starter;
            host->engine->setSpeedControl(throttle);
            host->transmission->setClutchPressure(1 - clutch);
            if (gear != host->transmission->getGear()) host->transmission->changeGear(gear);
            host->sim->m_dyno.m_enabled = dynoRpm > 0;
            host->sim->m_dyno.m_hold = true;
            host->sim->m_dyno.m_rotationSpeed = units::rpm(dynoRpm);
            host->vehicle->setRollingResistance(rolling + brakeForce * brake);
            const bool spark = ignition;
            const double revs = host->engine->getRpm();
            const int cylinders = std::min(host->engine->getCylinderCount(), 32);
            if (!spark) { armed = 0; if (revs > 500 && throttle > 0.1f) charged = true; }
            else if (!sparked && charged && revs > 300) { armed = cylinders >= 32 ? 0xffffffffu : (1u << cylinders) - 1; charged = false; }
            if (revs < 100) charged = false;
            sparked = spark;
            host->sim->startFrame(1 / 60.0);
            while (host->sim->simulateStep()) {
                if (armed) for (int i = 0; i < cylinders; ++i)
                    if ((armed >> i & 1u) && host->engine->getChamber(i)->isLit()) { armed &= ~(1u << i); popped |= 1u << i; }
                double a = std::fmod(-host->engine->getCrankshaft(0)->m_body.theta, 12.5663706);
                if (a < 0) a += 12.5663706;
                const int bin = (int)(a / 12.5663706 * 128) & 127;
                Piston *p = host->engine->getPiston(0);
                const double angle = p->getCylinderBank()->getAngle();
                pvX[bin] = (float)(-p->m_body.p_x * std::sin(angle) + p->m_body.p_y * std::cos(angle));
                pvP[bin] = (float)(host->engine->getChamber(0)->m_system.pressure() / 1000);
            }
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
JNI(jstring, load)(JNIEnv *env, jobject, jstring jdir, jint simHz, jint rotors, jfloatArray spec) {
    const char *c = env->GetStringUTFChars(jdir, nullptr);
    std::string dir = c;
    env->ReleaseStringUTFChars(jdir, c);
    if (rotors >= 0) chdir((dir + "/assets").c_str());
    twoStroke = rotors < 0;
    rotaryIdle = rotors > 0;
    if (rotors < 0) {
        delete two;
        two = new TwoStroke;
        voice = new RxVoice;   // a previous voice stays allocated
        voice->read(dir, *two);
        std::vector<int16_t> ir = wav(dir.substr(0, dir.find_last_of('/') + 1) + voice->muffler);
        std::string missing;
        // an imported engine may reuse the built-in RX100 sound
        if (ir.empty()) ir = wav(dir.substr(0, dir.find("/assets/")) + "/assets/engines/two-stroke/" + voice->muffler);
        if (ir.empty()) { ir = {32767}; missing = "\n" + voice->muffler; }
        voice->start(ir);
        return env->NewStringUTF((voice->name + missing).c_str());
    }
    if (rotors > 0) {
        float cfg[24] = {};
        env->GetFloatArrayRegion(spec, 0, 24, cfg);
        auto *r = new EngineHost;
        std::vector<int16_t> ir = wav(dir + "/assets/sound-library/smooth/smooth_39.wav");
        if (ir.empty()) ir = {32767};
        r->load(ir, simHz, cfg);
        rolling = r->vehicle->getRollingResistance();
        brakeForce = env->GetArrayLength(spec) > 24 ? [&] { float b; env->GetFloatArrayRegion(spec, 24, 1, &b); return (double)b; }() : 12000;
        host = new Host{r->engine, r->vehicle, r->transmission, r->sim};
        return env->NewStringUTF((std::to_string(rotors) + "-ROTOR").c_str());
    }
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
    std::string missing;
    for (int i = 0; i < out.engine->getExhaustSystemCount(); ++i) {
        ImpulseResponse *r = out.engine->getExhaustSystem(i)->getImpulseResponse();
        std::vector<int16_t> d = wav(r->getFilename());
        // scripts from a PC may point at folders that don't exist here: look up the file name
        const std::string file = r->getFilename().substr(r->getFilename().find_last_of("/\\") + 1);
        if (d.empty()) d = wav(dir + "/assets/engines/imported/" + file);
        if (d.empty()) d = wav(dir + "/es/sound-library/" + file);
        if (d.empty()) {
            d = {32767};
            if (missing.find(file) == std::string::npos) missing += "\n" + file;
        }
        sim->synthesizer().initializeImpulseResponse(d.data(), (unsigned)d.size(), r->getVolume(), i);
    }
    brakeForce = 12000;
    rolling = out.vehicle->getRollingResistance();
    host = new Host{out.engine, out.vehicle, out.transmission, sim};  // old engine stays allocated
    return env->NewStringUTF((out.engine->getName() + missing).c_str());
}
JNI(void, start)(JNIEnv *, jobject) {
    if (running || (!host && !twoStroke)) return;
    running = true;
    if (!twoStroke) {
        host->sim->startAudioRenderingThread();
        simThread = std::thread(loop);
    }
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
    if (simThread.joinable()) {
        simThread.join();
        host->sim->endAudioRenderingThread();
    }
}
JNI(void, controls)(JNIEnv *, jobject, jboolean ign, jboolean start, jfloat t, jfloat cl, jfloat br, jint g, jfloat foot) {
    brake = foot;
    ignition = ign; starter = start; throttle = t; clutch = cl; dynoRpm = (int)br; gear = g;
}
// header of 16 values, then 12 per cylinder
JNI(void, state)(JNIEnv *env, jobject, jfloatArray out) {
    if (twoStroke) {
        const TwoStroke &t = *two;
        float v[16 + 32 * 12 + 256] = {};
        const double rpm = t.omega * 9.5493, r = t.stroke / 2, torque = dynoRpm > 0 ? std::abs(t.torqueAvg) / 1.3558 : 0;
        v[0] = (float)rpm; v[1] = (float)t.speed; v[2] = (float)t.gear; v[3] = (float)(t.pc / 1000);
        v[4] = (float)t.redline; v[5] = (float)(t.vd * 1000); v[6] = 1; v[7] = (float)torque; v[8] = (float)(torque * rpm / 5252);
        v[13] = (float)t.theta; v[14] = (float)(popped.exchange(0) & 1);
        v[17] = (float)(r * std::cos(t.theta) + std::sqrt(t.rod * t.rod - std::pow(r * std::sin(t.theta), 2)));
        v[18] = v[20] = (float)(r * std::sin(t.theta)); v[19] = v[21] = (float)(r * std::cos(t.theta));
        v[24] = (float)(t.p / 1000); v[25] = (float)t.bore; v[26] = (float)(r + t.rod + 0.02);
        v[30] = (float)t.gears; v[32] = (float)t.bore; v[33] = (float)t.exhaustPort; v[34] = (float)t.transferPort;
        v[35] = (float)t.rod; v[36] = (float)t.stroke;
        for (int i = 0; i < 128; ++i) { v[400 + i] = pvX[i]; v[528 + i] = pvP[i]; }
        env->SetFloatArrayRegion(out, 0, 16 + 32 * 12 + 256, v);
        return;
    }
    if (!host) return;
    float v[16 + 32 * 12 + 256] = {};
    for (int i = 0; i < 128; ++i) { v[400 + i] = pvX[i]; v[528 + i] = pvP[i]; }
    std::lock_guard<std::mutex> lock(frame);
    Engine *e = host->engine;
    const int n = std::min(e->getCylinderCount(), 32);
    const double torque = dynoRpm > 0 ? std::abs(host->sim->getFilteredDynoTorque()) : 0;
    const double cycle = std::fmod(-e->getCrankshaft(0)->m_body.theta, 12.5663706);
    v[0] = (float)e->getRpm(); v[1] = (float)std::abs(host->vehicle->getSpeed());
    v[2] = (float)host->transmission->getGear();
    v[3] = (float)(e->getManifoldPressure() / 1000);
    v[4] = (float)units::toRpm(e->getRedline());
    v[5] = (float)(e->getDisplacement() / units::volume(1, units::L));
    v[6] = (float)n;
    v[7] = (float)(torque / units::torque(1, units::ft_lb));
    v[8] = (float)(v[7] * v[0] / 5252);
    v[9] = (float)e->getIntakeAfr();
    v[10] = (float)(e->getExhaustO2() * 100);
    v[11] = (float)(e->getTotalVolumeFuelConsumed() / units::volume(1, units::L));
    v[12] = (float)(e->getIntakeFlowRate() / units::scfm);
    v[13] = (float)(cycle < 0 ? cycle + 12.5663706 : cycle);
    for (int i = 0; i < n; ++i) {
        float *c = v + 16 + 12 * i;
        Piston *p = e->getPiston(i);
        ConnectingRod *rod = e->getConnectingRod(i), *master = rod->getMasterRod();
        CylinderBank *bank = p->getCylinderBank();
        // radial slave rods have no crankshaft of their own
        Crankshaft *crank = master ? master->getCrankshaft() : rod->getCrankshaft();
        CylinderHead *head = e->getHead(bank->getIndex());
        const double ox = crank->getPosX(), oy = crank->getPosY(), a = bank->getAngle();
        double x, y, mx, my;
        rod->m_body.localToWorld(0, rod->getBigEndLocal(), &x, &y);
        mx = x; my = y;
        if (master) master->m_body.localToWorld(0, master->getBigEndLocal(), &mx, &my);
        c[0] = (float)a;
        c[1] = (float)((p->m_body.p_x - ox) * -std::sin(a) + (p->m_body.p_y - oy) * std::cos(a));
        c[2] = (float)(x - ox); c[3] = (float)(y - oy);
        c[4] = (float)(mx - ox); c[5] = (float)(my - oy);
        c[6] = (float)(head->intakeValveLift(p->getCylinderIndex()) / units::distance(1, units::mm));
        c[7] = (float)(head->exhaustValveLift(p->getCylinderIndex()) / units::distance(1, units::mm));
        c[8] = (float)(e->getChamber(i)->m_system.pressure() / 1000);
        c[9] = (float)bank->getBore(); c[10] = (float)bank->getDeckHeight();
        c[11] = (float)p->getCylinderIndex();
    }
    const uint32_t fired = popped.exchange(0);
    v[14] = (float)(fired & 0xffff); v[15] = (float)(fired >> 16);
    env->SetFloatArrayRegion(out, 0, 16 + 32 * 12 + 256, v);
}
