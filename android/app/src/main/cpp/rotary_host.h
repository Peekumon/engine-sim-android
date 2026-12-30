#pragma once
#include "piston_engine_simulator.h"
#include "engine.h"
#include "direct_throttle_linkage.h"
#include "standard_valvetrain.h"
#include "units.h"
#include <vector>
#include <cstdint>

// Hardcoded 2.0 L inline-4 in neutral. Objects live for the whole process.
// Rotary engines: each rotor behaves like two 654 cc four-stroke cylinders (one firing per shaft turn)
struct EngineHost {
    Engine *engine = new Engine;
    Vehicle *vehicle = new Vehicle;
    Transmission *transmission = new Transmission;
    PistonEngineSimulator *sim = new PistonEngineSimulator;
    using Points = std::vector<std::pair<double, double>>;

    static Function *curve(const Points &p, double radius) {
        Function *f = new Function;
        f->initialize((int)p.size(), radius);
        for (auto &s : p) f->addSample(s.first, s.second);
        return f;
    }

    void load(const std::vector<int16_t> &ir, int simHz, const float *c) {  // cylinders, bore, stroke, rod (mm), redline, chamber cc, flywheel kg
        const double pi = 3.14159265358979;
        auto *throttle = new DirectThrottleLinkage;
        throttle->initialize({2.0});
        Engine::Parameters ep;
        ep.cylinderBanks = 1; const int n = (int)c[0];
        const double k = c[7]; ep.cylinderCount = n; ep.crankshaftCount = 1;
        ep.exhaustSystemCount = 1; ep.intakeCount = 1; ep.name = "I4";
        ep.starterTorque = units::torque(150 * k, units::ft_lb);
        ep.redline = units::rpm(c[4]); ep.throttle = throttle;
        ep.initialSimulationFrequency = simHz; ep.initialHighFrequencyGain = 0.01;
        ep.initialNoise = 1.0; ep.initialJitter = 0.5;
        engine->initialize(ep);

        const double stroke = units::distance(c[2], units::mm), bore = units::distance(c[1], units::mm);
        const double rodLen = units::distance(c[3], units::mm), comp = units::distance(32, units::mm);
        Crankshaft *crank = engine->getCrankshaft(0);
        Crankshaft::Parameters cp{};
        cp.mass = units::mass(15 * k, units::kg); cp.flywheelMass = units::mass(c[6], units::kg);
        cp.momentOfInertia = 0.2 * std::max(k, 0.15); cp.crankThrow = stroke / 2; cp.tdc = pi / 2;
        cp.frictionTorque = units::torque(8 * k, units::ft_lb); cp.rodJournals = n;
        crank->initialize(cp);
        double firing[8];
        for (int k = 0; k < n; ++k) firing[k] = k * 4 * pi / n;
        for (int i = 0; i < n; ++i) crank->setRodJournalAngle(i, std::fmod(firing[i], 2 * pi));

        CylinderBank *bank = engine->getCylinderBank(0);
        CylinderBank::Parameters bp{};
        bp.crankshaft = crank; bp.bore = bore; bp.deckHeight = stroke / 2 + rodLen + comp;
        bp.displayDepth = 0.5; bp.cylinderCount = n;
        bank->initialize(bp);

        for (int i = 0; i < n; ++i) {
            Piston *piston = engine->getPiston(i);
            ConnectingRod *rod = engine->getConnectingRod(i);
            Piston::Parameters pp{};
            pp.Rod = rod; pp.Bank = bank; pp.CylinderIndex = i;
            pp.CompressionHeight = comp; pp.mass = units::mass(400 * k, units::g);
            pp.BlowbyFlowCoefficient = GasSystem::k_28inH2O(0.1 * k);
            piston->initialize(pp);
            ConnectingRod::Parameters rp;
            rp.mass = units::mass(535 * k, units::g); rp.momentOfInertia = 0.0016 * k;
            rp.length = rodLen; rp.piston = piston; rp.crankshaft = crank; rp.journal = i;
            rod->initialize(rp);
        }

        Camshaft *cams[2];
        for (int c = 0; c < 2; ++c) {
            Function *lobe = new Function;
            lobe->initialize(101, units::angle(2.0, units::deg));
            for (int i = -50; i <= 50; ++i) {
                double x = i / 50.0, k = std::cos(x * pi / 2);
                lobe->addSample(x * units::angle(72, units::deg), units::distance(380, units::thou) * k * k);
            }
            cams[c] = new Camshaft;
            Camshaft::Parameters p;
            p.lobes = n; p.crankshaft = crank; p.lobeProfile = lobe;
            cams[c]->initialize(p);
            for (int i = 0; i < n; ++i)
                cams[c]->setLobeCenterline(i, 2 * pi + (c == 0 ? 1 : -1) * units::angle(106, units::deg) + firing[i]);
        }
        auto *valves = new StandardValvetrain;
        valves->initialize({cams[0], cams[1]});

        auto port = [k](double scale) {
            const double cfm[] = {0, 58, 103, 156, 214, 249, 268, 280, 280, 281};
            Points p;
            for (int i = 0; i < 10; ++i)
                p.push_back({units::distance(i * 50, units::thou), GasSystem::k_28inH2O(cfm[i] * scale * k)});
            return curve(p, units::distance(50, units::thou));
        };
        CylinderHead *head = engine->getHead(0);
        CylinderHead::Parameters hp{};
        hp.Bank = bank; hp.Valvetrain = valves;
        hp.IntakePortFlow = port(1.0); hp.ExhaustPortFlow = port(0.75);
        hp.CombustionChamberVolume = units::volume(c[5], units::cc);
        hp.IntakeRunnerVolume = units::volume(150 * k, units::cc);
        hp.IntakeRunnerCrossSectionArea = units::area(12 * k, units::cm2);
        hp.ExhaustRunnerVolume = units::volume(50 * k, units::cc);
        hp.ExhaustRunnerCrossSectionArea = units::area(12 * k, units::cm2);
        head->initialize(hp);

        Intake *intake = engine->getIntake(0);
        Intake::Parameters ip{};
        ip.volume = units::volume(1.3 * k, units::L); ip.CrossSectionArea = units::area(20 * k, units::cm2);
        ip.InputFlowK = GasSystem::k_carb(500 * k); ip.IdleFlowK = 0;
        ip.RunnerFlowRate = GasSystem::k_carb(200 * k); ip.IdleThrottlePlatePosition = 0.995;
        ip.MolecularAfr = 15.0; ip.RunnerLength = units::distance(10, units::inch); ip.VelocityDecay = 0.5;
        intake->initialize(ip);

        auto *impulse = new ImpulseResponse;
        impulse->initialize("ir.wav", 0.01);
        ExhaustSystem *ex = engine->getExhaustSystem(0);
        ExhaustSystem::Parameters xp{};
        xp.length = units::distance(72, units::inch);
        xp.collectorCrossSectionArea = units::area(20 * k, units::cm2);
        xp.outletFlowRate = GasSystem::k_carb(500 * k); xp.primaryTubeLength = units::distance(20, units::inch);
        xp.primaryFlowRate = GasSystem::k_carb(200 * k); xp.velocityDecay = 0.5;
        xp.audioVolume = 1.0; xp.impulseResponse = impulse;
        ex->initialize(xp);
        for (int i = 0; i < n; ++i) {
            head->setIntake(i, intake); head->setExhaustSystem(i, ex);
            head->setSoundAttenuation(i, 1.0); head->setHeaderPrimaryLength(i, units::distance(i * 2, units::inch));
        }

        IgnitionModule::Parameters ig;
        ig.cylinderCount = n; ig.crankshaft = crank; ig.revLimit = units::rpm(c[4] + 200);
        Points timing;
        const double adv[] = {12, 12, 20, 30, 38, 40, 40, 40};
        for (int i = 0; i < 8; ++i) timing.push_back({units::rpm(i * 1000), units::angle(adv[i] * 0.8, units::deg)});
        ig.timingCurve = curve(timing, units::rpm(1000));
        engine->getIgnitionModule()->initialize(ig);
        for (int i = 0; i < n; ++i) engine->getIgnitionModule()->setFiringOrder(i, firing[i]);

        Fuel::Parameters fp;
        fp.turbulenceToFlameSpeedRatio = curve({{0, 3}, {5, 7.5}, {10, 15}, {20, 30}, {45, 67.5}}, 5);
        engine->getFuel()->initialize(fp);
        CombustionChamber::Parameters cc{};
        cc.CrankcasePressure = cc.StartingPressure = units::pressure(1, units::atm);
        cc.StartingTemperature = units::celcius(25);
        cc.Fuel = engine->getFuel(); cc.Head = head;
        cc.MeanPistonSpeedToTurbulence = curve({{0, 0}, {10, 5}, {20, 10}, {30, 15}}, 10);
        for (int i = 0; i < n; ++i) { cc.Piston = engine->getPiston(i); engine->getChamber(i)->initialize(cc); }
        engine->calculateDisplacement();

        vehicle->initialize({c[8], c[9], c[10], c[11], c[12], c[13]});
        double *gears = new double[8];
        for (int i = 0; i < 8; ++i) gears[i] = c[16 + i];
        transmission->initialize({(int)c[15], gears, c[14]});

        Simulator::Parameters sp;
        sp.systemType = Simulator::SystemType::NsvOptimized;
        sim->initialize(sp);
        sim->setSimulationFrequency(simHz);
        sim->loadSimulation(engine, vehicle, transmission);
        sim->synthesizer().initializeImpulseResponse(ir.data(), (unsigned)ir.size(), 0.01f, 0);
    }
};
