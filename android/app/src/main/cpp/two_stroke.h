// Crankcase-scavenged, reed-valve, piston-ported two-stroke with a 1D expansion chamber (RX100-like).
#pragma once
#include <cstdio>
#include <cmath>
#include <algorithm>
#include <cstdlib>

struct TwoStroke {
    static constexpr int N = 40;                       // pipe cells
    static constexpr double FS = 44100, DT = 1 / FS, DX = 0.028, R = 287, G = 1.35, PA = 101325, TA = 300, PI = 3.14159265358979;
    // engine description, overridden by the .2s file
    double bore = 0.050, stroke = 0.050, rod = 0.095, compression = 6.8, caseRatio = 3.0, exhaustPort = 0.029, transferPort = 0.0375,
           exhaustWidth = 0.030, transferWidth = 0.070, header = 0.36, belly = 0.075, outlet = 2.4e-4, inertia = 0.012, limit = 8500,
           scatter = 0.12, redline = 9000, idleRpm = 1150, carbArea = 2.6e-4, reedArea = 7e-4, heat = 1.65, mass = 173,
           wheel = 0.29, brakeForce = 900, friction = 0.55, gears = 4, ratio[6] = {25, 17, 12.6, 10.2, 8.8, 7.8};
    double size = 1;                                   // displacement compared with the 98 cc original
    double area = 0, vd = 0, vc = 0, caseTdc = 0;
    // controls
    double throttle = 0, clutch = 1, brake = 0, dynoRpm = 0; bool ignition = false, starter = false; int gear = -1;
    // state
    double theta = PI, omega = 0, speed = 0, torqueAvg = 0;
    double m = PA * 1.1e-4 / (R * TA), T = TA, burned = 0, mc = PA * 3.6e-4 / (R * TA), Tc = TA, mi = PA * 2e-4 / (R * TA);
    double exhaust = 0;            // pressure signal for the synthesizer
    double p = PA, pc = PA, x = 0, burnLeft = 0, burnQ = 0, lastMass = 0, hp1 = 0, lp = 0, random = 1;
    double idleFill = 0.23, stored = 1, strength = 0;
    int bangs = 0;
    bool fired = false, open = false, burnt = false, quiet = false;
    double burnAngle = 0.85, caseFresh = 1, charge = 0.5, idleScrew = 1.6e-6, meanOmega = 0;
    bool lit = false, firedEvent = false, sparked = false;
    double rho[N], mom[N], ene[N], A[N];

    TwoStroke() { build(); }
    void build() {
        auto keep = [](double &v, double lo, double hi) { v = std::isfinite(v) ? std::min(hi, std::max(lo, v)) : lo; };
        // out-of-range values would blow up the gas solver, so every size is held to a sane range
        keep(bore, 0.03, 0.10); keep(stroke, 0.03, 0.10); keep(rod, 1.6 * stroke, 3 * stroke); keep(compression, 4, 12);
        keep(caseRatio, 2.3, 6); keep(exhaustPort, 0.4 * stroke, 0.75 * stroke); keep(transferPort, exhaustPort, 0.92 * stroke);
        keep(exhaustWidth, 0.01, 0.8 * bore); keep(transferWidth, 0.02, 1.8 * bore); keep(header, 0.1, 0.55); keep(belly, 0.04, 0.14);
        keep(inertia, 0.006, 0.2); keep(redline, 3000, 14000); keep(limit, 2500, redline); keep(idleRpm, 800, 2000);
        keep(gears, 1, 6); keep(mass, 50, 600); keep(wheel, 0.15, 0.45);
        size = stroke * bore * bore / (0.05 * 0.05 * 0.05);
        keep(outlet, 0.8e-4 * size, 8e-4 * size);
        for (double &r : ratio) keep(r, 3, 60);
        area = PI / 4 * bore * bore; vd = area * stroke; vc = vd / (compression - 1); caseTdc = caseRatio * vd;
        for (int i = 0; i < N; ++i) {                   // header, diffuser, belly, baffle cone, silencer
            const double s = (i + 0.5) * DX;
            const double d = s < header ? 0.032 : s < header + 0.28 ? 0.032 + (s - header) / 0.28 * (belly - 0.032) : s < header + 0.40 ? belly
                    : s < header + 0.54 ? belly - (s - header - 0.40) / 0.14 * (belly - 0.025) : 0.045;
            A[i] = PI / 4 * d * d; rho[i] = PA / (R * 450); mom[i] = 0; ene[i] = PA / (G - 1);
        }
    }
    // isentropic orifice, positive from (p1,T1) to the other side
    static double flow(double a, double p1, double T1, double p2, double T2) {
        if (a <= 0) return 0;
        double sign = 1;
        if (p2 > p1) { std::swap(p1, p2); std::swap(T1, T2); sign = -1; }
        const double r = std::max(p2 / p1, 0.54);
        const double f = std::sqrt(std::max(0.0, 2 * G / (G - 1) * (std::pow(r, 2 / G) - std::pow(r, (G + 1) / G))));
        return sign * 0.75 * a * p1 / std::sqrt(R * T1) * f;
    }
    double pressure(int i) const { return (G - 1) * (ene[i] - 0.5 * mom[i] * mom[i] / rho[i]); }

    // one audio sample; returns the pressure radiated by the tailpipe
    double step() {
        const double s = std::sin(theta), c = std::cos(theta), root = std::sqrt(rod * rod - 0.25 * stroke * stroke * s * s);
        const double xNew = stroke / 2 * (1 - c) + rod - root;
        const double dxdth = stroke / 2 * s + 0.25 * stroke * stroke * s * c / root;
        const double V = vc + area * xNew, Vold = vc + area * x, Vc = caseTdc - area * xNew, VcOld = caseTdc - area * x;
        x = xNew;
        T *= std::pow(Vold / V, G - 1); Tc *= std::pow(VcOld / Vc, G - 1);
        p = m * R * T / V; pc = mc * R * Tc / Vc;

        const double exPort = exhaustWidth * std::max(0.0, x - exhaustPort), trPort = transferWidth * std::max(0.0, x - transferPort);
        const double pi = mi * R * TA / 2e-4;
        // carburettor into the intake tract, then the reed petals into the crankcase
        // idle screw: a small governor holds about 1400 rpm with the throttle shut
        meanOmega += (omega - meanOmega) * DT * 6;
        if (throttle < 0.03 && meanOmega > 60 && meanOmega < 330)
            idleScrew = std::min(2.4e-5 * size, std::max(1.5e-6, idleScrew + (idleRpm * PI / 30 - meanOmega) * 6e-8 * DT));
        const double idle = throttle < 0.03 ? std::max(1.5e-6, idleScrew + (idleRpm * PI / 30 - omega) * 2e-8) : 6e-6;
        const double carb = flow(idle * (throttle < 0.03 ? 1 : size) + carbArea * size * std::pow(throttle, 1.6), PA, TA, pi, TA);
        const double reed = pi > pc ? flow(std::min(reedArea * size, (pi - pc) * 1e-7 * size), pi, TA, pc, Tc) : 0;
        mi += (carb - reed) * DT;
        const double tr = flow(trPort, pc, Tc, p, T);       // transfer port
        const double p0 = pressure(0), T0 = p0 / (rho[0] * R);
        const double ex = flow(exPort, p, T, p0, T0);       // exhaust port into the pipe

        // mass and energy balance of crankcase and cylinder
        auto update = [](double &mass, double &temp, double in, double tin) {
            const double next = std::max(1e-7, mass + in * DT);
            temp += in * DT * ((in > 0 ? G * tin : G * temp) - temp) / next;
            temp = std::min(3600.0, std::max(220.0, temp)); mass = next;
        };
        const double inCase = caseFresh * mc + (reed + std::max(0.0, -tr) * (1 - burned)) * DT;
        update(mc, Tc, reed, TA);
        update(mc, Tc, -tr, T);
        caseFresh = std::min(1.0, std::max(0.0, (inCase - std::max(0.0, tr) * DT * caseFresh) / mc));
        const double freshBefore = m * (1 - burned);
        update(m, T, tr, Tc);
        update(m, T, -ex, T0);
        const double fresh = freshBefore + (tr > 0 ? tr * DT * 0.92 * caseFresh : 0);   // some charge short-circuits
        burned = std::min(1.0, std::max(0.0, 1 - fresh * (1 - std::max(0.0, ex) * DT / std::max(m, 1e-7)) / m));

        // spark 20 degrees before top centre; weak charges misfire, which gives the uneven idle
        const bool past = theta > 2 * PI - (0.07 + 0.27 * std::min(1.0, omega / 550));   // CDI advances with rpm
        if (past && !sparked && ignition && omega > 25) {
            charge += 0.35 * ((1 - burned) - charge);     // mixing evens out cycle-to-cycle scatter
            // At idle so little fresh charge arrives that it takes several turns to collect a burnable one
            const bool idling = throttle < 0.05 && omega < 230 && !starter;
            stored += idling ? idleFill * (0.85 + 0.3 * std::rand() / (double)RAND_MAX) : 1;
            if (stored >= 1) {
                stored = idling ? stored - 1 : 0;
                burnt = true;
                // no two cycles burn alike: this scatter is what keeps the note from sounding machine-made
                const double n1 = std::rand() / (double)RAND_MAX, n2 = std::rand() / (double)RAND_MAX;
                burnQ = m * charge / 15.0 * 43e6 * heat * (idling ? 3.0 : 1) * (1 + scatter * (n1 + n2 - 1) * (omega < 300 ? 1.8 : 1));
                burnAngle = 0.85 * (0.85 + 0.3 * n2);
                burnLeft = 1; lit = true; firedEvent = true;
            }
        }
        sparked = past;
        if (!open && x > exhaustPort && omega > 15) {          // blowdown: the exhaust port has just opened
            const bool idling = ignition && throttle < 0.05 && omega < 230 && !starter;
            fired = burnt; burnt = false;
            quiet = idling && !fired;                          // the recorded idle already contains the dead turns
            strength = std::sqrt(std::min(1.0, std::max(0.0, p - PA) / 3.5e5));
            ++bangs;
        }
        open = x > exhaustPort;
        if (burnLeft > 0) {
            const double part = std::min(burnLeft, std::max(omega, 40.0) * DT / burnAngle);
            const double done = 1 - burnLeft, shape = PI / 2 * std::sin(PI * std::min(1.0, done + part / 2));
            T = std::min(3600.0, T + burnQ * part * shape * (G - 1) / (m * R));
            burned = std::min(1.0, burned + part * 0.95);
            burnLeft -= part;
        }
        T -= (T - 450) * DT * 40; Tc -= (Tc - 330) * DT * 20;          // wall heat

        // exhaust pipe: Rusanov finite volumes with area change and wall losses
        double fm[N + 1], fp[N + 1], fe[N + 1];
        fm[0] = ex / A[0]; fp[0] = p0 + (ex > 0 ? ex * ex / (A[0] * A[0] * rho[0]) : 0);
        fe[0] = ex / A[0] * G / (G - 1) * R * (ex > 0 ? T : T0);
        for (int i = 1; i < N; ++i) {
            const int l = i - 1;
            const double ul = mom[l] / rho[l], ur = mom[i] / rho[i], pl = pressure(l), pr = pressure(i);
            const double a = std::max(std::fabs(ul) + std::sqrt(G * pl / rho[l]), std::fabs(ur) + std::sqrt(G * pr / rho[i]));
            fm[i] = 0.5 * (mom[l] + mom[i] - a * (rho[i] - rho[l]));
            fp[i] = 0.5 * (mom[l] * ul + pl + mom[i] * ur + pr - a * (mom[i] - mom[l]));
            fe[i] = 0.5 * ((ene[l] + pl) * ul + (ene[i] + pr) * ur - a * (ene[i] - ene[l]));
        }
        const double pe = pressure(N - 1), Te = pe / (rho[N - 1] * R);
        const double tail = flow(outlet, pe, Te, PA, TA);               // silencer outlet
        fm[N] = tail / A[N - 1]; fp[N] = pe; fe[N] = fm[N] * G / (G - 1) * R * Te;
        for (int i = 0; i < N; ++i) {
            const double al = i ? 0.5 * (A[i] + A[i - 1]) : A[0], ar = i < N - 1 ? 0.5 * (A[i] + A[i + 1]) : A[i];
            const double pi0 = pressure(i), k = DT / (DX * A[i]);
            rho[i] = std::max(0.05, rho[i] - k * (fm[i + 1] * ar - fm[i] * al));
            mom[i] = (mom[i] - k * (fp[i + 1] * ar - fp[i] * al - pi0 * (ar - al))) * 0.9985;
            ene[i] -= k * (fe[i + 1] * ar - fe[i] * al) + (pi0 / (rho[i] * R) - 420) * rho[i] * R * DT * 30;
            ene[i] = std::max(ene[i], 0.5 * mom[i] * mom[i] / rho[i] + 2e4 / (G - 1));
        }
        const double radiated = (tail - lastMass) * FS; lastMass = tail;

        // same signal the original takes from each exhaust runner
        const double q = mom[0] * mom[0] / rho[0], loud = std::min(omega, 40.0) / 40.0;
        exhaust = loud * loud * loud * 1600 * ((p0 - PA) + 0.1 * 0.5 * q);
        dynamics(dxdth);
        lp += 0.2 * (radiated - lp); hp1 += 0.2 * (lp - hp1);        // absorption silencer
        return hp1 + 0.06 * (carb * 400);
    }
    void dynamics(double dxdth) {
        const double gas = (p - PA) * area * dxdth - (pc - PA) * area * dxdth;
        double torque = gas - (omega > 1 ? (friction + 0.0016 * omega + 3e-6 * omega * omega) * size : 0);
        if (starter && omega < 100) torque += 22 * size;                          // kick start
        // with the throttle shut the engine works against its own vacuum, so revs fall quickly
        if (omega > 230) torque -= (1 - throttle) * (1 - throttle) * 0.011 * size * (omega - 230);
        double coupling = 0;
        if (gear >= 0) {
            const double slip = omega - speed / wheel * ratio[gear];
            coupling = std::max(-16.0 * size, std::min(16.0 * size, slip * 0.6 * size)) * clutch;
        }
        double load = coupling;
        // idle speed control: the simplified model loses too much to carry the flywheel between sparse firings
        if (ignition && throttle < 0.05 && !starter && omega > 30 && omega < 230 && (gear < 0 || clutch < 0.1))
            torque += std::max(-2.0, std::min(4.0, (idleRpm * PI / 30 - omega) * 0.12)) * size;
        if (dynoRpm > 0) load += std::max(-25.0 * size, std::min(25.0 * size, (omega - dynoRpm * PI / 30) * 0.5));
        omega = std::max(0.0, omega + (torque - load) / (inertia) * DT);   // flywheel
        const double drive = gear >= 0 ? coupling * ratio[gear] / wheel * 0.9 : 0;
        const double drag = speed > 0.05 ? 25 + 0.33 * speed * speed + brakeForce * brake : 0;
        speed = std::max(0.0, speed + (drive - drag) / mass * DT);
        theta += omega * DT;
        if (theta >= 2 * PI) theta -= 2 * PI;
        torqueAvg += (load - torqueAvg) * DT * 8;
    }
};
