// A two-stroke voiced by its muffler file: each combustion in the simulation rings the recorded response once.
#pragma once
#include <fstream>
#include <sstream>
#include <string>
#include <vector>
#include <cstdint>
#include <cmath>
#include <algorithm>
#include "two_stroke.h"

struct RxVoice {
    std::string name = "TWO-STROKE", muffler = "rx100_muffler.wav";
    float volume = 1.0f, rideVolume = 0.5f, highpass = 1.4f;
    std::vector<float> ir;
    int onset = 0;              // where the bang begins inside the recording
    struct Ring { const std::vector<float> *from = nullptr; int first = 0, at = 0, length = 0; float gain = 0; } rings[96];
    int next = 0, seen = 0;
    float previous = 0;

    void ringOnce(int first, int length, float gain) {
        if (gain <= 0.001f || ir.empty()) return;
        rings[next] = {&ir, first, 0, std::min((int)ir.size() - first, length), gain};
        next = (next + 1) % 96;
    }
    // "key value" lines; lengths in metres
    void read(const std::string &path, TwoStroke &t) {
        std::ifstream f(path);
        for (std::string line; std::getline(f, line); ) {
            std::istringstream in(line);
            std::string key;
            if (!(in >> key) || key[0] == '#') continue;
            if (key == "name") { std::getline(in >> std::ws, name); continue; }
            if (key == "muffler") { in >> muffler; continue; }
            double v;
            if (!(in >> v)) continue;
            double *d = key == "bore" ? &t.bore : key == "stroke" ? &t.stroke : key == "rod" ? &t.rod : key == "compression" ? &t.compression
                    : key == "crankcase_ratio" ? &t.caseRatio : key == "exhaust_port" ? &t.exhaustPort : key == "transfer_port" ? &t.transferPort
                    : key == "exhaust_width" ? &t.exhaustWidth : key == "transfer_width" ? &t.transferWidth : key == "header_length" ? &t.header
                    : key == "chamber_diameter" ? &t.belly : key == "outlet_area" ? &t.outlet : key == "inertia" ? &t.inertia
                    : key == "rev_limit" ? &t.limit : key == "combustion_scatter" ? &t.scatter : key == "idle_firing" ? &t.idleFill : key == "redline" ? &t.redline
                    : key == "idle_rpm" ? &t.idleRpm : key == "carb_area" ? &t.carbArea : key == "reed_area" ? &t.reedArea : key == "power" ? &t.heat
                    : key == "mass" ? &t.mass : key == "wheel_radius" ? &t.wheel : key == "brake_force" ? &t.brakeForce : key == "friction" ? &t.friction : nullptr;
            if (key == "gears") {          // overall engine-to-wheel ratios, first gear first
                int count = 1;
                t.ratio[0] = v;
                while (count < 6 && in >> t.ratio[count]) ++count;
                t.gears = count;
                continue;
            }
            if (d) *d = v;
            else if (key == "volume") volume = (float)v;
            else if (key == "ride_volume") rideVolume = (float)v;
            else if (key == "ride_highpass") highpass = (float)v;
        }
        t.idleFill = std::min(1.0, std::max(0.15, t.idleFill));
        t.build();
    }
    void start(const std::vector<int16_t> &recording) {
        ir.assign(recording.begin(), recording.end());
        for (float &v : ir) v /= 32768.0f;
        int peak = 0;
        for (size_t i = 0; i < ir.size(); ++i) if (std::fabs(ir[i]) > std::fabs(ir[peak])) peak = (int)i;
        onset = std::max(0, peak - 350);
    }
    float low[2] = {0, 0}, mix = 0, cutoff = 0;
    // advance the engine n samples and render their sound
    template <class Step> void render(int16_t *out, int n, TwoStroke &t, Step step) {
        for (int i = 0; i < n; ++i) {
            step();
            if (t.bangs != seen) {
                seen = t.bangs;
                const double rpm = std::max(600.0, t.omega * 9.5493);
                const float riding = (float)std::min(1.0, std::max(0.0, (rpm - 2200) / 900));
                const float power = t.fired ? 0.75f + 0.25f * (float)t.throttle : 0.18f + 0.35f * (float)t.strength;   // unfired: air pumping through
                if (!t.quiet) {
                    ringOnce(0, std::max(2500, (int)(44100 * 60 / rpm * 3 + (1 - riding) * 9000)), volume * power * (1 - riding));
                    // under way only the bang itself is heard before the next one arrives
                    ringOnce(onset, (int)(44100 * 60 / rpm * 1.15) + 100, rideVolume * power * riding);
                    mix = riding;
                    cutoff = (float)(rpm / 60 * highpass);
                }
            }
            float y = 0;
            for (Ring &r : rings) {
                if (!r.from || r.at >= r.length) continue;
                const int left = r.length - r.at;
                const int fade = std::min(600, r.length / 4 + 1);
                y += (*r.from)[r.first + r.at] * r.gain * (left < fade ? left / (float)fade : 1) * (r.first && r.at < 40 ? r.at / 40.0f : 1);
                ++r.at;
            }
            // more pulses per second pile up: hold the loudness steady, then soft-limit
            y *= (float)(1.0 / std::sqrt(std::max(1.0, t.omega / 250)));
            // the tuned pipe passes little of the slow firing note itself once on song
            const float k = std::min(0.5f, 6.2831853f * cutoff / 44100);
            float thin = y;
            for (float &l : low) { l += k * (thin - l); thin -= l; }
            y += mix * (1.6f * thin - y);
            if (std::fabs(y) > 0.8f) y = std::copysign(0.8f + 0.2f * std::tanh((std::fabs(y) - 0.8f) * 5), y);
            out[i] = (int16_t)(y * 32767);
        }
    }
};
