#include "capture.hpp"
#include <cassert>
#include <cstdio>
#include <thread>

static void testVirtualAudioNames() {
    for (auto name : {L"CABLE Input", L"Speakers (VB-Audio)", L"VB-CABLE",
                      L"Virtual Audio Driver", L"Virtual-Audio-Driver",
                      L"VIRTUAL SPEAKERS (USB)", L"VirtualDrivers", L"Steam Streaming Speakers",
                      L"Line 1 (Virtual Audio Cable)", L"VoiceMeeter Input", L"pAdEaR", L"声桥"})
        assert(isVirtualAudioName(name));
    for (auto name : {L"Realtek(R) Audio", L"NVIDIA HDMI Output", L"USB Headset", L"扬声器", L""})
        assert(!isVirtualAudioName(name));
}

// Exercise the real HKCU recovery journal without changing the test machine's default outputs.
struct TestAudio {
    std::array<wstring, ERole_enum_count> ids{L"speaker", L"hdmi", L"headset"};
    wstring silent;
    ERole fail = ERole_enum_count;
    wstring defaultId(ERole role) const { return ids[role]; }
    void setDefault(const wstring& id, ERole role) {
        if (role == fail) throw wstring(L"device unavailable");
        ids[role] = id;
    }
    bool muted(const wstring& id) const { return silent == id; }
    void setMute(const wstring& id, bool mute) { silent = mute ? id : L""; }
};

static void testAudioRecovery() {
    const auto path = L"Software\\PadEarRouteTest-" + std::to_wstring(GetCurrentProcessId());
    const AudioSettings settings{path.c_str()};
    TestAudio audio;
    const auto original = audio.ids;
    const AudioChoice cable{AudioMode::Virtual, L"cable"};
    bool failed = false;
    auto clean = [&] {
        for (auto key : pendingRole) assert(settings.read(key).empty());
        for (auto key : {pendingTarget, pendingUnmute, pendingRemute}) assert(settings.read(key).empty());
        assert(!failed);
    };
    audio.silent = cable.targetId;
    {
        AudioTakeoverGuard guard(audio, failed, settings);
        assert(guard.activate(cable) == cable.targetId);
        assert(audio.silent.empty() && settings.read(pendingRemute) == cable.targetId);
        assert(settings.read(pendingTarget) == cable.targetId);
        for (auto role : {eConsole, eMultimedia, eCommunications}) {
            assert(audio.ids[role] == cable.targetId);
            assert(settings.read(pendingRole[role]) == original[role]);
        }
    }
    assert(audio.ids == original && audio.silent == cable.targetId);
    clean();

    // Fail after the first role has changed, while the virtual endpoint is temporarily unmuted.
    audio.fail = eMultimedia;
    try {
        AudioTakeoverGuard guard(audio, failed, settings);
        guard.activate(cable);
        assert(false);
    } catch (const wstring&) {}
    assert(audio.ids == original && audio.silent == cable.targetId);
    clean();
    audio.fail = ERole_enum_count;
    audio.ids[eConsole] = cable.targetId;
    {
        AudioTakeoverGuard guard(audio, failed, settings);
        guard.activate(cable);
        assert(settings.read(pendingRole[eConsole]).empty());
    }
    assert(audio.ids[eConsole] == cable.targetId);
    clean();

    // Simulate a crash, a manual output change, and one unplugged device on the next launch.
    settings.write(pendingTarget, cable.targetId);
    for (auto role : {eConsole, eMultimedia, eCommunications}) settings.write(pendingRole[role], original[role]);
    audio.ids = {L"cable", L"new output", L"cable"};
    audio.fail = eCommunications;
    assert(!restorePending(audio, settings));
    assert(audio.ids[eConsole] == L"speaker" && audio.ids[eMultimedia] == L"new output");
    assert(settings.read(pendingRole[eConsole]).empty() && settings.read(pendingRole[eMultimedia]).empty());
    assert(settings.read(pendingRole[eCommunications]) == L"headset");
    assert(settings.read(pendingTarget) == cable.targetId);
    audio.fail = ERole_enum_count;
    assert(restorePending(audio, settings));
    assert(audio.ids[eCommunications] == L"headset");
    clean();

    audio.silent.clear();
    for (auto mode : {AudioMode::Mirror, AudioMode::Mute}) {
        AudioTakeoverGuard guard(audio, failed, settings);
        auto id = guard.activate({mode, {}});
        assert(id == (mode == AudioMode::Mute ? L"speaker" : L""));
        assert(settings.read(pendingUnmute) == id && audio.silent == id);
    }
    assert(audio.silent.empty());
    clean();
    audio.silent = L"speaker";
    {
        AudioTakeoverGuard guard(audio, failed, settings);
        guard.activate({AudioMode::Mute, {}});
        assert(settings.read(pendingUnmute).empty());
    }
    assert(audio.silent == L"speaker");
    settings.write(pendingUnmute, L"speaker");
    assert(restorePending(audio, settings) && audio.silent.empty());
    clean();
    assert(RegDeleteKeyW(HKEY_CURRENT_USER, settings.path) == ERROR_SUCCESS);
}

// Exercise non-48 kHz conversion across variable block boundaries before the wire test.
static void testConversion() {
    WAVEFORMATEX fmt{WAVE_FORMAT_IEEE_FLOAT, 2, 44100, 352800, 8, 32, 0};
    StereoConverter converter(fmt);
    std::vector<float> input(2 * 44100);
    for (size_t i = 0; i < input.size(); i += 2) {
        input[i] = 0.5f;
        input[i+1] = -0.25f;
    }
    int count = 0;
    for (int n = 0; n < 44100; n += 533) {
        converter.feed(reinterpret_cast<BYTE*>(input.data() + n*2), std::min(533, 44100-n),
            [&](const Frame& pcm) {
                ++count;
                for (size_t i = 0; i < pcm.size(); i += 2) {
                    assert(pcm[i] == 16384 && pcm[i+1] == -8192);
                }
            });
    }
    assert(count == 200);
}

int main(int argc, char** argv) {
    testConversion();
    testVirtualAudioNames();
    if (argc == 1 || (argc == 2 && !std::strcmp(argv[1], "--self-test"))) {
        testAudioRecovery();
        std::puts("OK: conversion, virtual device matching, HKCU rollback and recovery");
        return 0;
    }
    if (argc != 3) return 1;
    WSADATA data;
    if (WSAStartup(MAKEWORD(2, 2), &data)) return 1;
    int result = 0;
    try {
        std::atomic_bool cancel(false);
        LanSender sender;
        std::string addr(argv[1]);
        sender.open(std::wstring(addr.begin(), addr.end()), argv[2], cancel);
        auto next = Clock::now();
        for (int i = 0; i < 800; i++) {
            Frame f;
            tone(f, i % 200);
            sender.push(f);
            next += 5ms;
            std::this_thread::sleep_until(next);
        }
        sender.finish();
        std::puts("OK");
    } catch (const wstring& error) {
        std::fwprintf(stderr, L"%ls\n", error.c_str());
        result = 2;
    }
    WSACleanup();
    return result;
}
