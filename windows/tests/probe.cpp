#include "capture.hpp"
#include <cassert>
#include <cstdio>
#include <thread>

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
