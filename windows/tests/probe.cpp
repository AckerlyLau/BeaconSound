#include "capture.hpp"
#include "pairing.hpp"
#include "lan_pairing.hpp"
#include <cassert>
#include <cstdio>
#include <thread>

static void testPairing() {
    const std::string code = "ABCDEFGHJKLM";
    const std::array<BYTE, 16> tag{0x8a,0xbc,0x48,0xdd,0x66,0x52,0x09,0x4e,
                                   0x0a,0x3a,0xb1,0xe7,0x6b,0x65,0x06,0x1f};
    assert(discoverTag(code) == tag);
    const auto path = L"Software\\PadEarPairTest-" + std::to_wstring(GetCurrentProcessId());
    assert(!saveCode(path.c_str(), "invalid"));
    assert(saveCode(path.c_str(), code));
    BYTE raw[4096];
    DWORD size = sizeof(raw);
    assert(!RegGetValueW(HKEY_CURRENT_USER, path.c_str(), L"SavedCode", RRF_RT_REG_BINARY, nullptr, raw, &size));
    assert(size > code.size() && std::search(raw, raw + size, code.begin(), code.end()) == raw + size);
    assert(loadCode(path.c_str()) == code);
    assert(saveCode(path.c_str(), {}) && loadCode(path.c_str()).empty());
    assert(!RegDeleteKeyW(HKEY_CURRENT_USER, path.c_str()));
}

static void testCaptureLatency() {
    assert(captureDuration(0) == 200000);
    assert(captureDuration(100000) == 200000);
    assert(captureDuration(180000) == 360000);
    auto priority = GetThreadPriority(GetCurrentThread());
    { CapturePriority guard; }
    assert(GetThreadPriority(GetCurrentThread()) == priority);
    std::vector<Frame> frames(6);
    trimCaptureBurst(frames, false);
    assert(frames.size() == 6);
    frames.resize(9);
    for (size_t i = 0; i < frames.size(); ++i) frames[i][0] = short(i);
    trimCaptureBurst(frames, true);
    assert(frames.size() == 9);
    trimCaptureBurst(frames, false);
    assert(frames.size() == 4 && frames.front()[0] == 5 && frames.back()[0] == 8);
}

static void testSilence() {
    SilenceGate gate;
    const Clock::time_point now{};
    assert(gate.step(now, 0, false) == SilenceGate::Heartbeat);
    assert(gate.step(now + 999ms, 15, false) == SilenceGate::Wait);
    assert(gate.step(now + 1s, 0, false) == SilenceGate::Heartbeat);
    assert(gate.step(now + 1005ms, 16, false) == SilenceGate::Audio);
    assert(gate.step(now + 5s, 15, false) == SilenceGate::Audio);
    assert(gate.step(now + 5005ms, 0, false) == SilenceGate::Heartbeat);
    assert(gate.step(now + 5010ms, 0, true) == SilenceGate::Audio);
    assert(!gate.sleeping);
}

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

// Exercise the real byte-stream negotiation on a local TCP connection, including the
// two-second UDP probe. --wifi uses an actual JCA receiver for the successful PLAY.
static std::unique_ptr<LanSender> testOffer(const std::string& offered, char expected, bool reachable) {
    Socket server, pc, tablet;
    server.handle = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    int size = sizeof(addr);
    assert(!bind(server.handle, (sockaddr*)&addr, size) && !listen(server.handle, 1));
    assert(!getsockname(server.handle, (sockaddr*)&addr, &size));
    pc.handle = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    assert(!connect(pc.handle, (sockaddr*)&addr, size));
    tablet.handle = accept(server.handle, nullptr, nullptr);
    assert(tablet.handle != INVALID_SOCKET);
    std::atomic_bool cancel(false);
    std::thread peer([&] {
        char hello[4];
        tablet.readExact(hello, 4, GetTickCount64() + 3000, cancel);
        assert(!memcmp(hello, "PEA2", 4));
        if (!expected) {
            tablet.write("OK01", 4);
            return;
        }
        tablet.write("OK", 2);
        Sleep(20);
        tablet.write("02", 2);
        if (offered.empty()) {
            const BYTE empty[4]{};
            tablet.write(empty, 4);
        } else {
            const BYTE len = 9, tail[3]{BYTE(reachable ? 42868 >> 8 : 0), BYTE(reachable ? 42868 & 255 : 1), 12};
            tablet.write(&len, 1);
            tablet.write("127.0.0.1", 9);
            tablet.write(tail, 3);
            tablet.write(offered.data(), 12);
        }
        char mode;
        tablet.readExact(&mode, 1, GetTickCount64() + 4800, cancel);
        assert(mode == expected);
        if (mode == 'B') {
            BYTE idle[2], length[2], payload[1275];
            auto until = GetTickCount64() + 1500;
            tablet.readExact(idle, 2, until, cancel);
            assert(!idle[0] && !idle[1]);
            tablet.readExact(length, 2, until, cancel);
            int size = (length[0] << 8) | length[1];
            assert(size > 0 && size <= 1275);
            tablet.readExact(payload, size, until, cancel);
            int error;
            auto decoder = opus_decoder_create(48000, 2, &error);
            short pcm[1920];
            assert(decoder && opus_decode(decoder, payload, size, pcm, 960, 0) == 960);
            assert(*std::max_element(pcm, pcm + 1920) > 500);
            opus_decoder_destroy(decoder);
        }
    });
    bool saved = false, legacy = false;
    auto start = Clock::now();
    auto result = BluetoothSender::negotiate(pc, cancel, [&](const wstring& ip, const std::string& code) {
        assert(ip == L"127.0.0.1" && code == offered);
        saved = true;
    }, legacy);
    assert(Clock::now() - start < 2500ms);
    assert(!legacy && saved == !offered.empty() && bool(result) == (expected == 'W'));
    if (expected == 'B') {
        BluetoothSender bt(pc);
        bt.idle();
        for (int i = 0; i < 4; ++i) {
            Frame frame;
            tone(frame, i);
            bt.push(frame);
        }
    }
    peer.join();
    return result;
}

int main(int argc, char** argv) {
    WSADATA data;
    if (WSAStartup(MAKEWORD(2, 2), &data)) return 1;
    testConversion();
    testVirtualAudioNames();
    if (argc == 1 || (argc == 2 && !std::strcmp(argv[1], "--self-test"))) {
        testPairing();
        testSilence();
        testCaptureLatency();
        testAudioRecovery();
        testOffer({}, 0, false);
        testOffer({}, 'B', false);
        testOffer("ABCDEFGHJKLM", 'B', false);
        WSACleanup();
        std::puts("OK: WASAPI period, priority restore, burst trimming, PEA2/OK01, missing/unreachable LAN -> B + Opus, HMAC, DPAPI, idle, conversion, virtual device matching, HKCU rollback and recovery");
        return 0;
    }
    if (argc != 3) return 1;
    int result = 0;
    try {
        std::atomic_bool cancel(false);
        auto sender = std::make_unique<LanSender>();
        std::string addr(argv[1]), code(argv[2]);
        if (addr == "--pair") {
            const auto tablets = searchTablets(cancel, {htonl(INADDR_LOOPBACK)});
            assert(tablets.size() == 1 && tablets[0].name == L"PadEar Test" && tablets[0].address == L"127.0.0.1");
            addr = argv[2]; // Exercise the manually addressed pairing path too.
            code = PairExchange().request(wstring(addr.begin(), addr.end()), cancel, [](const wstring& digits) {
                std::printf("SAS %ls\n", digits.c_str());
                std::fflush(stdout);
            });
            char expected[13]{};
            assert(std::scanf("%12s", expected) == 1 && code == expected);
        }
        if (addr == "--wifi") sender = testOffer(code, 'W', true);
        else sender->open(wstring(addr.begin(), addr.end()), code, cancel);
        auto next = Clock::now();
        for (int i = 0; i < 800; i++) {
            if (i == 0 || i == 400) sender->idle();
            Frame f;
            tone(f, i % 200);
            sender->push(f);
            next += 5ms;
            std::this_thread::sleep_until(next);
        }
        sender->finish();
        std::puts("OK");
    } catch (const wstring& error) {
        std::fwprintf(stderr, L"%ls\n", error.c_str());
        result = 2;
    }
    WSACleanup();
    return result;
}
