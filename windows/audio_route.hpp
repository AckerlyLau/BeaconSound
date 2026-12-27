#pragma once
#include "transport.hpp"
#include <audioclient.h>
#include <endpointvolume.h>
#include <mmdeviceapi.h>
#include <wrl/client.h>
#include <initguid.h>
#include <functiondiscoverykeys_devpkey.h>
#include <algorithm>
#include <cwctype>
#include <vector>

using Microsoft::WRL::ComPtr;

inline void checkAudio(HRESULT result, const wchar_t* hint) {
    if (FAILED(result)) {
        wchar_t code[24];
        swprintf(code, 24, L" (0x%08lX)", static_cast<unsigned long>(result));
        throw wstring(hint) + code;
    }
}

inline constexpr wchar_t preferences[] = L"Software\\PadEar";
enum class AudioMode : DWORD { Mirror, Mute, Virtual };
struct AudioChoice {
    AudioMode mode;
    wstring targetId;
};
struct AudioEndpoint {
    wstring id, name;
};

inline bool isVirtualAudioName(const wstring& name) {
    wstring lower = name;
    std::transform(lower.begin(), lower.end(), lower.begin(), [](wchar_t c) { return wchar_t(towlower(c)); });
    for (auto part : {L"cable input", L"vb-audio", L"vb-cable", L"virtual audio driver",
                      L"virtual-audio-driver", L"virtual speaker",
                      L"virtualdrivers", L"steam streaming speakers", L"virtual audio cable",
                      L"voicemeeter", L"padear", L"声桥"})
        if (lower.find(part) != wstring::npos) return true;
    return false;
}

// Windows 10/11 audio policy ABI. IUnknown occupies slots 0..2, SetDefaultEndpoint is slot 13.
inline constexpr GUID CLSID_CPolicyConfigClient =
    {0x870af99c, 0x171d, 0x4f9e, {0xaf, 0x0d, 0xe6, 0x3d, 0xf4, 0x0c, 0x2b, 0xc9}};
inline constexpr GUID IID_IPolicyConfig =
    {0xf8679f50, 0x850a, 0x41cf, {0x9c, 0x72, 0x43, 0x0f, 0x29, 0x02, 0x90, 0xc8}};
struct DeviceShareMode;
struct IPolicyConfig : IUnknown {
    virtual HRESULT STDMETHODCALLTYPE GetMixFormat(PCWSTR, WAVEFORMATEX**) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetDeviceFormat(PCWSTR, INT, WAVEFORMATEX**) = 0;
    virtual HRESULT STDMETHODCALLTYPE ResetDeviceFormat(PCWSTR) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetDeviceFormat(PCWSTR, WAVEFORMATEX*, WAVEFORMATEX*) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetProcessingPeriod(PCWSTR, INT, PINT64, PINT64) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetProcessingPeriod(PCWSTR, PINT64) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetShareMode(PCWSTR, DeviceShareMode*) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetShareMode(PCWSTR, DeviceShareMode*) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetPropertyValue(PCWSTR, const PROPERTYKEY&, PROPVARIANT*) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetPropertyValue(PCWSTR, const PROPERTYKEY&, PROPVARIANT*) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetDefaultEndpoint(PCWSTR deviceId, ERole role) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetEndpointVisibility(PCWSTR, BOOL) = 0;
};

inline ComPtr<IMMDeviceEnumerator> audioDevices() {
    ComPtr<IMMDeviceEnumerator> devices;
    checkAudio(CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL,
        IID_PPV_ARGS(&devices)), L"无法打开 Windows 音频服务");
    return devices;
}

inline wstring endpointId(IMMDevice* device) {
    LPWSTR id = nullptr;
    checkAudio(device->GetId(&id), L"无法读取播放设备标识");
    std::unique_ptr<wchar_t, decltype(&CoTaskMemFree)> holder(id, CoTaskMemFree);
    return id;
}

inline std::vector<AudioEndpoint> virtualOutputs() {
    auto devices = audioDevices();
    ComPtr<IMMDeviceCollection> outputs;
    checkAudio(devices->EnumAudioEndpoints(eRender, DEVICE_STATE_ACTIVE, &outputs), L"无法枚举播放设备");
    UINT count = 0;
    checkAudio(outputs->GetCount(&count), L"无法读取播放设备列表");
    std::vector<AudioEndpoint> result;
    for (UINT i = 0; i < count; ++i) {
        ComPtr<IMMDevice> device;
        ComPtr<IPropertyStore> props;
        if (FAILED(outputs->Item(i, &device)) || FAILED(device->OpenPropertyStore(STGM_READ, &props))) continue;
        PROPVARIANT value{};
        wstring name;
        if (SUCCEEDED(props->GetValue(PKEY_Device_FriendlyName, &value)) &&
            value.vt == VT_LPWSTR && value.pwszVal) name = value.pwszVal;
        PropVariantClear(&value);
        if (isVirtualAudioName(name)) result.push_back({endpointId(device.Get()), name});
    }
    return result;
}

class WindowsAudio {
    ComPtr<IMMDeviceEnumerator> devices = audioDevices();
    ComPtr<IPolicyConfig> policy;
    ComPtr<IAudioEndpointVolume> control;
    wstring volumeId;

    IAudioEndpointVolume* volume(const wstring& id) {
        if (control && id == volumeId) return control.Get();
        ComPtr<IMMDevice> device;
        checkAudio(devices->GetDevice(id.c_str(), &device), L"找不到播放设备，请刷新列表");
        checkAudio(device->Activate(__uuidof(IAudioEndpointVolume), CLSCTX_ALL, nullptr,
            reinterpret_cast<void**>(control.ReleaseAndGetAddressOf())), L"无法控制播放设备的静音状态");
        volumeId = id;
        return control.Get();
    }
public:
    wstring defaultId(ERole role) {
        ComPtr<IMMDevice> device;
        checkAudio(devices->GetDefaultAudioEndpoint(eRender, role, &device), L"找不到默认播放设备");
        return endpointId(device.Get());
    }
    void setDefault(const wstring& id, ERole role) {
        if (!policy) {
            checkAudio(CoCreateInstance(CLSID_CPolicyConfigClient, nullptr, CLSCTX_ALL, IID_IPolicyConfig,
                reinterpret_cast<void**>(policy.GetAddressOf())), L"系统不支持自动切换输出，请选择其他模式");
        }
        checkAudio(policy->SetDefaultEndpoint(id.c_str(), role), L"切换输出失败，请刷新设备或选择其他模式");
    }
    bool muted(const wstring& id) {
        BOOL muted = FALSE;
        checkAudio(volume(id)->GetMute(&muted), L"无法读取播放设备的静音状态");
        return muted != FALSE;
    }
    void setMute(const wstring& id, bool muted) {
        checkAudio(volume(id)->SetMute(muted, nullptr), L"无法更改播放设备的静音状态");
    }
};

struct AudioSettings {
    PCWSTR path = preferences;

    wstring read(PCWSTR name) const {
        DWORD bytes = 0;
        auto result = RegGetValueW(HKEY_CURRENT_USER, path, name, RRF_RT_REG_SZ, nullptr, nullptr, &bytes);
        if (result == ERROR_FILE_NOT_FOUND || result == ERROR_PATH_NOT_FOUND) return {};
        checkAudio(HRESULT_FROM_WIN32(result), L"无法读取音频设置");
        wstring value(bytes / sizeof(wchar_t) + 1, L'\0');
        checkAudio(HRESULT_FROM_WIN32(RegGetValueW(HKEY_CURRENT_USER, path, name, RRF_RT_REG_SZ,
            nullptr, value.data(), &bytes)), L"无法读取音频设置");
        value.resize(wcslen(value.c_str()));
        return value;
    }
    void write(PCWSTR name, const wstring& value) const {
        LSTATUS result;
        if (value.empty()) {
            result = RegDeleteKeyValueW(HKEY_CURRENT_USER, path, name);
            if (result == ERROR_FILE_NOT_FOUND || result == ERROR_PATH_NOT_FOUND) return;
        } else {
            result = RegSetKeyValueW(HKEY_CURRENT_USER, path, name, REG_SZ, value.c_str(),
                                     DWORD((value.size() + 1) * sizeof(wchar_t)));
        }
        checkAudio(HRESULT_FROM_WIN32(result), L"无法保存音频设置，请检查系统权限");
    }
    // Persist the recovery record before touching Windows audio, including on sudden power loss.
    void flushBeforeSwitch() const {
        HKEY key;
        checkAudio(HRESULT_FROM_WIN32(RegOpenKeyExW(HKEY_CURRENT_USER, path, 0, KEY_QUERY_VALUE, &key)),
            L"无法打开音频恢复记录");
        const auto result = RegFlushKey(key);
        RegCloseKey(key);
        checkAudio(HRESULT_FROM_WIN32(result), L"无法保存音频恢复记录");
    }
};

inline constexpr PCWSTR pendingRole[] = {
    L"PendingRestoreConsole", L"PendingRestoreMultimedia", L"PendingRestoreCommunications"
};
inline constexpr PCWSTR pendingTarget = L"PendingVirtualId";
inline constexpr PCWSTR pendingUnmute = L"PendingUnmuteEndpointId";
inline constexpr PCWSTR pendingRemute = L"PendingRemuteEndpointId";

// A failed restore stays on disk for a retry. Snapshot all roles before setting any of them,
// since changing a default can also affect another role on the same endpoint.
template<class Audio>
bool restorePending(Audio& audio, const AudioSettings& settings = {}) noexcept {
    bool ok = true;
    try {
        const auto target = settings.read(pendingTarget);
        std::array<wstring, ERole_enum_count> originals;
        for (auto role : {eConsole, eMultimedia, eCommunications}) {
            try {
                auto id = settings.read(pendingRole[role]);
                if (id.empty()) continue;
                if (!target.empty() && id != target && audio.defaultId(role) == target) originals[role] = id;
                else settings.write(pendingRole[role], {}); // No target or the user already changed output.
            } catch (...) { ok = false; }
        }
        for (auto role : {eConsole, eMultimedia, eCommunications}) {
            if (originals[role].empty()) continue;
            try {
                audio.setDefault(originals[role], role);
                settings.write(pendingRole[role], {});
            } catch (...) { ok = false; }
        }
        if (ok && !target.empty()) settings.write(pendingTarget, {});
    } catch (...) { ok = false; }
    for (auto key : {pendingUnmute, pendingRemute}) {
        try {
            const auto id = settings.read(key);
            if (id.empty()) continue;
            const bool muted = key == pendingRemute;
            audio.setMute(id, muted);
            settings.write(key, {});
        } catch (...) { ok = false; }
    }
    return ok;
}

template<class Audio>
class AudioTakeoverGuard {
    Audio& audio;
    bool& restoreFailed;
    AudioSettings settings;
    bool armed = false;
public:
    AudioTakeoverGuard(Audio& audio, bool& failed, AudioSettings settings = {})
        : audio(audio), restoreFailed(failed), settings(settings) {}
    AudioTakeoverGuard(const AudioTakeoverGuard&) = delete;
    AudioTakeoverGuard& operator=(const AudioTakeoverGuard&) = delete;

    // Arm only after the peer accepts the connection. The returned ID also pins WASAPI capture.
    wstring activate(const AudioChoice& choice) {
        if (choice.mode == AudioMode::Mirror) return {};
        if (!restorePending(audio, settings))
            throw wstring(L"上次输出尚未恢复，请接回原设备后重试，或使用同时出声模式");
        if (choice.mode == AudioMode::Mute) {
            const wstring id = audio.defaultId(eConsole);
            if (!audio.muted(id)) {
                armed = true;
                settings.write(pendingUnmute, id);
                settings.flushBeforeSwitch();
                audio.setMute(id, true);
            }
            return id;
        }

        const auto& target = choice.targetId;
        if (target.empty()) throw wstring(L"请刷新并选择虚拟声卡");
        std::array<wstring, ERole_enum_count> originals;
        for (auto role : {eConsole, eMultimedia, eCommunications}) originals[role] = audio.defaultId(role);
        const bool wasMuted = audio.muted(target);
        if (!wasMuted && std::all_of(originals.begin(), originals.end(),
            [&](const wstring& id) { return id == target; })) return target;
        armed = true;
        settings.write(pendingTarget, target);
        for (auto role : {eConsole, eMultimedia, eCommunications})
            if (originals[role] != target) settings.write(pendingRole[role], originals[role]);
        if (wasMuted) settings.write(pendingRemute, target);
        settings.flushBeforeSwitch();
        if (wasMuted) audio.setMute(target, false);
        for (auto role : {eConsole, eMultimedia, eCommunications})
            if (originals[role] != target) audio.setDefault(target, role);
        return target;
    }
    ~AudioTakeoverGuard() {
        if (armed && !restorePending(audio, settings)) restoreFailed = true;
    }
};
