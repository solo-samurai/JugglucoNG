#!/usr/bin/env python3
"""Exercise the production watch Clone lane preparation and native commit proof."""
from pathlib import Path
import os
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
CPP = ROOT / "Common/src/main/cpp"
source = (CPP / "sensoren.hpp").read_text()
start = source.index("  int prepareWearCloneLane(")
method = source[start:source.index("\n  // Existing Clone framing", start)]
roster_start = source.index("  bool sendWearCloneRoster(")
roster = source[roster_start:source.index("\n  int update(", roster_start)]
fixture = r'''
#include <cassert>
#include <functional>
#include <string>
#include <string_view>
#include "wearclonesource.hpp"

using crypt_t = int;
struct Host {
    bool wearos = false, hasname = true, receive = false, pass = true;
    std::string name = "WCS-0123456789a";
    bool receivedatafrom() const { return receive; }
    bool haspass() const { return pass; }
    const char *getname() const { return name.c_str(); }
};
struct ScanData { uint32_t t; int value = 100; bool valid() const { return value > 0; } };
using senddata_t = unsigned char;
struct sensor { int identity; uint16_t next = 9, prev = 8; };
struct subdata { const senddata_t *data; int offset, length; };

struct SensorGlucoseData {
    ScanData scan{42};
    WearCloneCommitProof committed;
    bool shareable = true;
    bool canShareWearCloneReadOnly() const { return shareable; }
    const ScanData *lastValidStream() const { return &scan; }
    int wearCloneCommitSource(uint32_t t) const { return committed.source(t); }
};
static std::string profile = "old";
static long long accepted = 42;
static int expectedSource = 1;
bool javaMaySendWearCloneLane(const char *, long long time, int source) { return time == accepted && source == expectedSource; }
std::string javaExportCalibrationProfile(const char *) { return profile; }
struct Connect {
    int writes = 0;
    std::vector<int> rosterOffsets;
    std::vector<int> rosterIds;
    int32_t rosterLast = -1;
    bool senddata(crypt_t *, const std::vector<subdata> &parts, std::string_view path) {
        assert(path == "sensors/sensors.dat");
        rosterOffsets.clear(); rosterIds.clear();
        for (auto &part : parts) {
            rosterOffsets.push_back(part.offset);
            if (part.offset == 0) rosterLast = *reinterpret_cast<const int32_t *>(part.data);
            else {
                const auto &record = *reinterpret_cast<const sensor *>(part.data);
                assert(record.next == 0 && record.prev == 0);
                rosterIds.push_back(record.identity);
            }
        }
        return true;
    }
    bool ok = true;
    std::function<void()> after;
    bool pushMirrorCalibrationProfile(crypt_t *, const std::string &path,
                                      const std::string &json) {
        assert(path == "mirror/calibration/sensor.json");
        assert(json == profile);
        ++writes;
        if (after) after();
        return ok;
    }
};
struct Sender {
    sensor descriptors[4] = {{11}, {22}, {33}, {44}};
    static constexpr std::string_view sensorfile = "sensors/sensors.dat";
    sensor *getsensor(int i) { return &descriptors[i]; }
    const char *shortsensorname_chars(int) { return "sensor"; }
'''
main = r'''
};
int main() {
    Host host;
    assert(isWearCloneSourceHost(host));
    host.wearos = true; assert(!isWearCloneSourceHost(host)); host.wearos = false;
    host.receive = true; assert(!isWearCloneSourceHost(host)); host.receive = false;
    host.pass = false; assert(!isWearCloneSourceHost(host)); host.pass = true;
    host.name = "WCS-0123456789!"; assert(!isWearCloneSourceHost(host));
    SensorGlucoseData lane, second;
    Connect connection;
    Sender sender;
    auto prepare = [&](SensorGlucoseData &sensor) {
        return sender.prepareWearCloneLane(nullptr, &connection, 0, &sensor);
    };
    // Marking ownership before the native write is insufficient.
    assert(prepare(lane) == 2 && connection.writes == 0);
    lane.committed.note(42, true);
    assert(prepare(lane) == 1 && connection.writes == 1);
    // Secondary or unrelated peer lane does not inherit the first lane proof.
    assert(prepare(second) == 2 && connection.writes == 1);
    // A peer row at the exact same time cannot replace the local commit proof.
    lane.committed.note(42, false);
    assert(prepare(lane) == 2 && connection.writes == 1);
    lane.committed.note(42, true);
    connection.after = [] { accepted = -1; };
    assert(prepare(lane) == 2 && connection.writes == 2);
    accepted = 42;
    connection.after = [] { profile = "new"; };
    assert(prepare(lane) == 2 && connection.writes == 3);
    connection.after = {};
    std::string exactProfile;
    assert(sender.prepareWearCloneLane(nullptr, &connection, 0, &lane, &exactProfile) == 1 &&
           connection.writes == 4);
    assert(exactProfile == "new");
    profile = "changed";
    assert(!sender.wearCloneLaneStillAllowed(0, &lane, exactProfile));
    profile = "new";
    connection.ok = false;
    assert(prepare(lane) == 0 && connection.writes == 5);
    connection.ok = true; profile = "";
    assert(prepare(lane) == 2 && connection.writes == 5);
    // Relay is not a local commit. It must match the independent companion
    // receipt; losing that exact receipt blocks the already-stored lane.
    profile = "new"; lane.committed.noteCompanion(42);
    assert(!lane.committed.matches(42) && lane.committed.source(42) == 2);
    assert(prepare(lane) == 2 && connection.writes == 5);
    expectedSource = 2;
    assert(prepare(lane) == 1 && connection.writes == 6);
    lane.committed.note(42, true);
    assert(prepare(lane) == 2 && connection.writes == 6);
    expectedSource = 1;
    // A native Dexcom identity contains its pairing material. Even a fresh
    // locally committed lane cannot emit a profile or reach the roster.
    second.shareable = false;
    second.committed.note(42, true);
    assert(prepare(second) == 2 && connection.writes == 6);
    assert(!sender.wearCloneLaneStillAllowed(0, &second, profile));
    int rosterCursor = 0;
    assert(sender.sendWearCloneRoster(nullptr, &connection, {0, 3}, rosterCursor));
    assert((connection.rosterIds == std::vector<int>{11, 44}));
    assert((connection.rosterOffsets == std::vector<int>{0, sizeof(sensor), 4*sizeof(sensor)}));
    assert(rosterCursor == 4 && connection.rosterLast == 3);
    // A formerly skipped lower slot is not lost behind the overall cursor.
    assert(sender.sendWearCloneRoster(nullptr, &connection, {1}, rosterCursor));
    assert((connection.rosterIds == std::vector<int>{22}));
    assert(rosterCursor == 4 && connection.rosterLast == 3);
    // Exact native row copy does not accidentally include a subsequent peer append.
    ScanData source[] = {{40, 100}, {42, 110}, {43, 333}};
    int raw[] = {99, 109, 333};
    uint16_t temps[] = {310, 311, 399};
    WearClonePollSnapshot<ScanData, int> snap;
    lane.committed.note(42, true);
    assert(snap.capture(source, raw, temps, 0, 2, [&](uint32_t t) { return lane.committed.matches(t); }));
    source[1].value = 177; raw[1] = 176; temps[1] = 390;
    assert(snap.terminal == 42 && snap.polls.size() == 2 && snap.polls[1].value == 110);
    assert(snap.raw[1] == 109 && snap.temperatures[1] == 311);
    WearClonePollSnapshot<ScanData, int> rejected;
    assert(!rejected.capture(source, raw, temps, 0, 3, [&](uint32_t t) { return lane.committed.matches(t); }));
}
'''
with tempfile.TemporaryDirectory() as temp:
    src = Path(temp) / "source.cpp"
    out = Path(temp) / "source"
    src.write_text(fixture + method + roster + main)
    subprocess.run([os.environ.get("CXX", "c++"), "-std=c++20", "-DWEAROS",
                    "-I", str(CPP), str(src), "-o", str(out)], check=True)
    subprocess.run([str(out)], check=True)
print("Wear Clone host role, exact commit, handback, calibration, sparse roster and immutable capture checks passed")
