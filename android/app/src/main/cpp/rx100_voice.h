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
    float volume = 1.0f, pipeHz = 750, pipeQ = 0.9f, mix = 0;
    struct Band { float z1 = 0, z2 = 0; } bands[2];
    std::vector<float> ir;
    struct Ring { int at = -1, length = 0; float gain = 0; } rings[32];
    int next = 0, seen = 0;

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
                    : key == "rev_limit" ? &t.limit : key == "combustion_scatter" ? &t.scatter : key == "idle_firing" ? &t.idleFill : nullptr;
            if (d) *d = v;
            else if (key == "volume") volume = (float)v;
            else if (key == "pipe_hz") pipeHz = (float)v;
            else if (key == "pipe_q") pipeQ = (float)v;
        }
        t.build();
    }
    void start(const std::vector<int16_t> &samples) {
        ir.assign(samples.begin(), samples.end());
        for (float &s : ir) s /= 32768.0f;
    }
    // advance the engine n samples and render their sound
    template <class Step> void render(int16_t *out, int n, TwoStroke &t, Step step) {
        for (int i = 0; i < n; ++i) {
            step();
            if (t.bangs != seen) {
                seen = t.bangs;
                const double rpm = std::max(600.0, t.omega * 9.5493);
                const float riding = (float)std::min(1.0, std::max(0.0, (rpm - 1600) / 2000));
                Ring &r = rings[next];
                next = (next + 1) % 32;
                r.at = 0;
                // at idle the whole recording rings out; at speed each bang is cut short by the next ones
                r.length = std::min((int)ir.size(), std::max(2000, (int)(44100 * 60 / rpm * (4 - 2 * riding) + (1 - riding) * 11000)));
                r.gain = volume * (float)(0.7 + 0.5 * std::min(1.0, t.strength)) * (1 - 0.55f * riding) * (float)(0.75 + 0.25 * t.throttle + 0.25 * (1 - riding));
                mix = riding;
            }
            float y = 0;
            for (Ring &r : rings) {
                if (r.at < 0) continue;
                const float s = ir[r.at];
                const int left = r.length - r.at;
                y += s * r.gain * (left < 600 ? left / 600.0f : 1);
                if (++r.at >= r.length) r.at = -1;
            }
            // under way the expansion chamber is in tune and rings: two band-pass stages, faded in with speed
            const float w = 6.2831853f * pipeHz / 44100, alpha = std::sin(w) / (2 * pipeQ), a0 = 1 + alpha;
            float ring = y;
            for (Band &b : bands) {
                const float v = alpha / a0 * ring + b.z1;
                b.z1 = b.z2 + 2 * std::cos(w) / a0 * v;
                b.z2 = -alpha / a0 * ring - (1 - alpha) / a0 * v;
                ring = v;
            }
            y += mix * (2.4f * ring - 0.85f * y);
            if (std::fabs(y) > 0.8f) y = std::copysign(0.8f + 0.2f * std::tanh((std::fabs(y) - 0.8f) * 5), y);
            out[i] = (int16_t)(y * 32767);
        }
    }
};
