#pragma once
#include "audio_route.hpp"
#include <avrt.h>
#include <mmreg.h>
#include <chrono>
#include <cmath>

using Clock = std::chrono::steady_clock;
using namespace std::chrono_literals;

// Work in the current endpoint's native mix format, including 44.1 kHz float
// and multichannel HDMI. Keep fractional position across WASAPI buffers.
class StereoConverter {
    int channels, stride, rate, width;
    bool floating;
    int position = 0;
    float left = 0, right = 0;
    bool started = false;
    Frame frame{};
    size_t used = 0;

    float sample(const BYTE* p) const {
        if (floating) {
            float value;
            memcpy(&value, p, 4);
            return std::isfinite(value) ? value : 0;
        }
        int32_t value = 0;
        memcpy(reinterpret_cast<BYTE*>(&value) + 4 - width, p, width);
        return float(value) / 2147483648.f;
    }
    static short asShort(float value) {
        return static_cast<short>(std::clamp(value * 32768.f, -32768.f, 32767.f));
    }
public:
    explicit StereoConverter(const WAVEFORMATEX& format) {
        channels = format.nChannels;
        stride = format.nBlockAlign;
        rate = format.nSamplesPerSec;
        width = format.wBitsPerSample / 8;
        DWORD type = format.wFormatTag;
        if (type == WAVE_FORMAT_EXTENSIBLE && format.cbSize >= 22)
            type = reinterpret_cast<const WAVEFORMATEXTENSIBLE&>(format).SubFormat.Data1;
        floating = type == WAVE_FORMAT_IEEE_FLOAT;
        if ((!floating && type != WAVE_FORMAT_PCM) || (floating && width != 4) ||
            width < 2 || width > 4 || channels < 1 || channels * width > stride ||
            rate < 8000 || rate > 384000)
            throw wstring(L"不支持当前声音格式，请在系统中选用 48 kHz 立体声。");
    }
    template<class Emit>
    void feed(const BYTE* data, UINT count, Emit emit) {
        for (UINT i = 0; i < count; ++i) {
            float l = 0, r = 0;
            if (data) {
                const BYTE* p = data + i * stride;
                l = sample(p);
                r = channels == 1 ? l : sample(p + width);
                if (channels >= 3 && channels != 4) {
                    float center = sample(p + 2 * width) * .7071f;
                    l += center;
                    r += center;
                }
                for (int c = (channels == 4 ? 2 : 4); c + 1 < channels; c += 2) {
                    l += .5f * sample(p + c * width);
                    r += .5f * sample(p + (c + 1) * width);
                }
            }
            if (!started) { left = l; right = r; started = true; }
            while (position < 48000) {
                const float fraction = float(position) / 48000.f;
                frame[used++] = asShort(left + fraction * (l - left));
                frame[used++] = asShort(right + fraction * (r - right));
                if (used == frame.size()) { emit(frame); used = 0; }
                position += rate;
            }
            position -= 48000;
            left = l;
            right = r;
        }
    }
};

inline void tone(Frame& frame, int segment) {
    // Two quiet notes, with 10 ms fades.
    for (int i = 0; i < 240; ++i) {
        int n = (segment % 100) * 240 + i;
        double fade = std::clamp(std::min(n, 19200 - n) / 480., 0., 1.);
        double hz = segment < 100 ? 440. : 660.;
        short sample = short(3300. * fade * std::sin(6.283185307179586 * n * hz / 48000.));
        frame[2*i] = frame[2*i+1] = sample;
    }
}

// A silent login never opens the tablet's audio channel. After sound, tolerate short pauses.
class SilenceGate {
    Clock::time_point holdUntil{}, nextHeartbeat{};
public:
    enum Action { Audio, Heartbeat, Wait };
    bool sleeping = false;

    Action step(Clock::time_point now, int maximum, bool testing) {
        if (maximum >= 16 || testing) holdUntil = now + 4s;
        if (now < holdUntil) {
            sleeping = false;
            return Audio;
        }
        if (sleeping && now < nextHeartbeat) return Wait;
        sleeping = true;
        nextHeartbeat = now + 1s;
        return Heartbeat;
    }
};

class CapturePriority {
    SystemLibrary avrt{L"avrt.dll"};
    HANDLE task = nullptr;
    decltype(&AvRevertMmThreadCharacteristics) revert =
        avrt.get<decltype(&AvRevertMmThreadCharacteristics)>("AvRevertMmThreadCharacteristics");
    int previous = GetThreadPriority(GetCurrentThread());
public:
    CapturePriority() {
        auto enter = avrt.get<decltype(&AvSetMmThreadCharacteristicsW)>("AvSetMmThreadCharacteristicsW");
        DWORD index = 0;
        if (enter && revert) task = enter(L"Pro Audio", &index);
        if (previous != THREAD_PRIORITY_ERROR_RETURN)
            SetThreadPriority(GetCurrentThread(), THREAD_PRIORITY_TIME_CRITICAL);
    }
    ~CapturePriority() {
        if (task) revert(task);
        if (previous != THREAD_PRIORITY_ERROR_RETURN) SetThreadPriority(GetCurrentThread(), previous);
    }
};

inline REFERENCE_TIME captureDuration(REFERENCE_TIME period) {
    return std::max<REFERENCE_TIME>(period * 2, 200000);
}

inline void trimCaptureBurst(std::vector<Frame>& frames, bool testing) {
    if (!testing && frames.size() > 6) frames.erase(frames.begin(), frames.end() - 4);
}

class Loopback {
    ComPtr<IAudioClient> client;
    ComPtr<IAudioCaptureClient> capture;
    std::unique_ptr<StereoConverter> converter;
public:
    explicit Loopback(const wstring& endpointId = {}) {
        auto devices = audioDevices();
        ComPtr<IMMDevice> endpoint;
        if (endpointId.empty())
            checkAudio(devices->GetDefaultAudioEndpoint(eRender, eConsole, &endpoint),
                L"找不到默认播放设备，请检查 Windows 声音设置");
        else
            checkAudio(devices->GetDevice(endpointId.c_str(), &endpoint), L"找不到所选播放设备，请刷新列表");
        checkAudio(endpoint->Activate(__uuidof(IAudioClient), CLSCTX_ALL, nullptr,
            reinterpret_cast<void**>(client.GetAddressOf())), L"无法打开播放设备");
        WAVEFORMATEX* raw = nullptr;
        checkAudio(client->GetMixFormat(&raw), L"读取声音格式失败");
        std::unique_ptr<WAVEFORMATEX, decltype(&CoTaskMemFree)> format(raw, CoTaskMemFree);
        converter = std::make_unique<StereoConverter>(*format);
        REFERENCE_TIME defaultPeriod = 0;
        client->GetDevicePeriod(&defaultPeriod, nullptr);
        checkAudio(client->Initialize(AUDCLNT_SHAREMODE_SHARED, AUDCLNT_STREAMFLAGS_LOOPBACK,
            captureDuration(defaultPeriod), 0, raw, nullptr), L"回环采集初始化失败，请关闭独占音频应用");
        checkAudio(client->GetService(IID_PPV_ARGS(&capture)), L"无法取得回环音频");
    }

    void stream(Sender& sender, std::atomic_bool& cancel, std::atomic_bool& test,
                std::atomic_int& peak, bool idleRelease, void (*idleChanged)(bool)) {
        CapturePriority priority;
        SilenceGate gate;
        idleRelease = idleRelease && sender.supportsIdle();
        checkAudio(client->Start(), L"启动音频采集失败");
        timeBeginPeriod(1);
        struct Timer { ~Timer() { timeEndPeriod(1); } } timer;
        auto lastAudio = Clock::now();
        auto nextSilence = lastAudio + 35ms;
        int testSegment = 200;
        auto sendOne = [&](Frame frame) {
            if (test.exchange(false)) testSegment = 0;
            const bool testing = testSegment < 200;
            if (testing) tone(frame, testSegment++);
            int maximum = 0;
            for (short value : frame) maximum = std::max(maximum, std::abs(int(value)));
            peak.store(maximum);
            if (idleRelease) {
                bool wasIdle = gate.sleeping;
                auto action = gate.step(Clock::now(), maximum, testing);
                if (wasIdle != gate.sleeping) idleChanged(gate.sleeping);
                if (action == SilenceGate::Heartbeat) return sender.idle();
                if (action == SilenceGate::Wait) return sender.pollIdle();
            }
            sender.push(frame);
        };
        std::vector<Frame> frames;
        frames.reserve(6);
        while (!cancel) {
            UINT32 count = 0;
            checkAudio(capture->GetNextPacketSize(&count), L"播放设备已更换，请重新连接");
            if (count == 0) {
                // WASAPI may not emit packets when the last audio app goes idle.
                auto now = Clock::now();
                if (now >= nextSilence) {
                    sendOne({});
                    nextSilence += 5ms;
                    if (nextSilence < now - 5ms) nextSilence = now + 5ms;
                }
                Sleep(1);
                continue;
            }
            BYTE* data = nullptr;
            DWORD flags = 0;
            checkAudio(capture->GetBuffer(&data, &count, &flags, nullptr, nullptr),
                       L"读取系统声音失败，请重新连接");
            frames.clear();
            converter->feed((flags & AUDCLNT_BUFFERFLAGS_SILENT) ? nullptr : data, count,
                            [&](const Frame& f) { frames.push_back(f); });
            checkAudio(capture->ReleaseBuffer(count), L"释放采集缓冲区失败");
            trimCaptureBurst(frames, testSegment < 200 || test.load());
            for (auto& frame : frames) if (!cancel) sendOne(frame);
            lastAudio = Clock::now();
            nextSilence = lastAudio + 35ms;
        }
        client->Stop();
    }
};
