// RX100 voice: the idle recording at low revs, then single firing cycles from the ride, overlapped at the engine's rate.
#pragma once
#include <cmath>
#include <cstdlib>
#include <algorithm>
#include "rx100_samples.h"

struct RxSampler {
    static constexpr int COUNT = sizeof(RX_MARK) / sizeof(RX_MARK[0]), IDLE = sizeof(RX_IDLE) / sizeof(RX_IDLE[0]);
    struct Grain { double mark = 0, rate = 1; int half = 0, at = 0; } grains[12];
    double idleAt = 0, due = 0, level = 0, rpm = 0;
    int last = 0, slot = 0;

    float next(double engineRpm, double throttle, bool firing) {
        rpm += (engineRpm - rpm) * 0.003;
        const double target = rpm < 150 ? 0 : firing ? 1 : 0.25;
        level += (target - level) * 0.001;
        const double blend = std::min(1.0, std::max(0.0, (rpm - 1900) / 800));

        idleAt += std::min(1.4, std::max(0.35, rpm / 1430));
        while (idleAt >= IDLE) idleAt -= IDLE;
        const int i = (int)idleAt, j = (i + 1) % IDLE;
        const double idle = RX_IDLE[i] + (RX_IDLE[j] - RX_IDLE[i]) * (idleAt - i);

        if (--due <= 0) {
            const double period = 44100 * 60 / std::max(1500.0, rpm);
            // carry on with the next recorded cycle while its speed still fits, otherwise jump to one that does
            int pick = last + 1;
            if (pick >= COUNT - 1 || std::fabs(RX_PERIOD[pick] / period - 1) > 0.04 || std::rand() % 40 == 0) {
                double best = 1e9;
                for (int k = 1; k < COUNT - 1; ++k) {
                    const double score = std::fabs(RX_PERIOD[k] / period - 1) + 0.02 * (std::rand() / (double)RAND_MAX);
                    if (score < best) { best = score; pick = k; }
                }
            }
            last = pick;
            const double rate = std::min(1.5, std::max(0.7, RX_PERIOD[pick] / period));
            const double used = std::fabs(rate - 1) < 0.06 ? 1 : rate;   // only repitch outside the recorded range
            grains[slot] = {(double)RX_MARK[pick], used, (int)(period), -(int)(period)};
            slot = (slot + 1) % 12;
            due += period;
        }
        double ride = 0;
        for (auto &g : grains) {
            if (g.at >= g.half) continue;
            const double pos = g.mark + g.at * g.rate;
            const int a = std::max(0, std::min((int)pos, (int)(sizeof(RX_DRIVE) / sizeof(RX_DRIVE[0])) - 2));
            const double w = 0.5 + 0.5 * std::cos(3.14159265358979 * g.at / g.half);
            ride += w * (RX_DRIVE[a] + (RX_DRIVE[a + 1] - RX_DRIVE[a]) * (pos - a));
            ++g.at;
        }
        const double load = 0.75 + 0.25 * throttle;
        return (float)(level * (idle * (1 - blend) + ride * load * blend) / 32768);
    }
};
