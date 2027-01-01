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
    std::string name = "TWO-STROKE", muffler = "rx100_muffler.wav", ride = "";
    float volume = 1.0f, rideVolume = 1.0f;
    std::vector<float> ir, road;
    struct Ring { const std::vector<float> *from = nullptr; int at = 0, length = 0; float gain = 0; } rings[96];
    int next = 0, seen = 0;
    float previous = 0;

    void ringOnce(const std::vector<float> &from, int length, float gain) {
        if (gain <= 0.001f || from.empty()) return;
        rings[next] = {&from, 0, std::min((int)from.size(), length), gain};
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
            if (key == "ride_muffler") { in >> ride; continue; }
            double v;
            if (!(in >> v)) continue;
            double *d = key == "bore" ? &t.bore : key == "stroke" ? &t.stroke : key == "rod" ? &t.rod : key == "compression" ? &t.compression
                    : key == "crankcase_ratio" ? &t.caseRatio : key == "exhaust_port" ? &t.exhaustPort : key == "transfer_port" ? &t.transferPort
                    : key == "exhaust_width" ? &t.exhaustWidth : key == "transfer_width" ? &t.transferWidth : key == "header_length" ? &t.header
                    : key == "chamber_diameter" ? &t.belly : key == "outlet_area" ? &t.outlet : key == "inertia" ? &t.inertia
                    : key == "rev_limit" ? &t.limit : key == "combustion_scatter" ? &t.scatter : key == "idle_firing" ? &t.idleFill : nullptr;
            if (d) *d = v;
            else if (key == "volume") volume = (float)v;
            else if (key == "ride_volume") rideVolume = (float)v;
        }
        t.build();
    }
    void start(const std::vector<int16_t> &idle, const std::vector<int16_t> &riding) {
        ir.assign(idle.begin(), idle.end());
        for (float &v : ir) v /= 32768.0f;
        // level the riding muffler to the same energy as the recorded firing
        road.assign(riding.begin(), riding.begin() + std::min<size_t>(riding.size(), 6000));
        double a = 0, b = 1e-9;
        for (size_t i = 0; i < ir.size() && i < 6000; ++i) a += ir[i] * ir[i];
        for (float v : road) b += (double)v * v;
        const float level = (float)std::sqrt(a / b);
        for (float &v : road) v *= level;
    }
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
                    ringOnce(ir, std::max(2500, (int)(44100 * 60 / rpm * 3 + (1 - riding) * 9000)), volume * power * (1 - riding));
                    // small timing-free variation stands in for turbulence in the pipe
                    ringOnce(road, 6000, rideVolume * power * riding * (0.9f + 0.2f * std::rand() / (float)RAND_MAX));
                }
            }
            float y = 0;
            for (Ring &r : rings) {
                if (!r.from || r.at >= r.length) continue;
                const int left = r.length - r.at;
                y += (*r.from)[r.at++] * r.gain * (left < 600 ? left / 600.0f : 1);
            }
            // more pulses per second pile up: hold the loudness steady, then soft-limit
            y *= (float)(1.0 / std::sqrt(std::max(1.0, t.omega / 250)));
            if (std::fabs(y) > 0.8f) y = std::copysign(0.8f + 0.2f * std::tanh((std::fabs(y) - 0.8f) * 5), y);
            out[i] = (int16_t)(y * 32767);
        }
    }
};
