#pragma once
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <winsock2.h>
#include <mswsock.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <ws2bth.h>
#include <bluetoothapis.h>
#include <bcrypt.h>
#include <opus.h>
#include <algorithm>
#include <array>
#include <vector>
#include <atomic>
#include <cstring>
#include <functional>
#include <memory>
#include <string>

using std::wstring;
using Frame = std::array<short, 480>; // 240 stereo samples, little endian PCM16
static_assert(sizeof(Frame) == 960);

inline bool validCode(const std::string& code) {
    return code.size() == 12 && code.find_first_not_of("ABCDEFGHJKLMNPQRSTUVWXYZ23456789") == std::string::npos;
}

using OnPair = std::function<void(const wstring&, const std::string&)>;

struct Socket {
    SOCKET handle = INVALID_SOCKET;
    Socket() = default;
    Socket(const Socket&) = delete;
    ~Socket() { close(); }
    void close() {
        if (handle != INVALID_SOCKET) closesocket(handle);
        handle = INVALID_SOCKET;
    }
    void openUdp() {
        handle = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
        if (handle == INVALID_SOCKET) throw wstring(L"无法创建局域网连接。");
        BOOL off = FALSE, on = TRUE;
        DWORD returned = 0;
        WSAIoctl(handle, SIO_UDP_CONNRESET, &off, sizeof(off), nullptr, 0, &returned, nullptr, nullptr);
        setsockopt(handle, SOL_SOCKET, SO_BROADCAST, (char*)&on, sizeof(on));
    }
    void write(const void* data, int size) {
        const char* p = static_cast<const char*>(data);
        while (size > 0) {
            int sent = send(handle, p, size, 0);
            if (sent <= 0) throw wstring(L"发送中断，请检查连接并重新开始。");
            size -= sent;
            p += sent;
        }
    }
    int read(void* data, int capacity, int timeoutMs, sockaddr_in* source = nullptr) {
        fd_set readSet;
        FD_ZERO(&readSet);
        FD_SET(handle, &readSet);
        timeval timeout{timeoutMs / 1000, (timeoutMs % 1000) * 1000};
        int ready = select(0, &readSet, nullptr, nullptr, &timeout);
        if (ready < 0) throw wstring(L"等待接收端回复失败，错误码 ") + std::to_wstring(WSAGetLastError());
        if (ready == 0) return 0;
        int size = sizeof(sockaddr_in);
        int len = source ? recvfrom(handle, static_cast<char*>(data), capacity, 0, (sockaddr*)source, &size)
                         : recv(handle, static_cast<char*>(data), capacity, 0);
        if (source && (len == 0 || (len < 0 && (WSAGetLastError() == WSAECONNRESET ||
                                               WSAGetLastError() == WSAEMSGSIZE)))) return 0;
        if (len <= 0) throw wstring(L"未收到回复，请确认安卓端已开始接收。");
        return len;
    }
    void readExact(void* data, int size, ULONGLONG deadline, const std::atomic_bool& cancel) {
        for (int count = 0; count < size;) {
            if (cancel || GetTickCount64() >= deadline) throw wstring(L"蓝牙接收端没有响应。");
            count += read(static_cast<char*>(data) + count, size - count, 150);
        }
    }
};

class Sender {
public:
    virtual void push(const Frame& pcm) = 0;
    virtual void idle() = 0;
    virtual void pollIdle() {}
    virtual bool supportsIdle() const { return true; }
    virtual void finish() noexcept {}
    virtual ~Sender() = default;
};

inline std::array<BYTE, 16> discoverTag(const std::string& code) {
    BCRYPT_ALG_HANDLE sha = nullptr;
    if (BCryptOpenAlgorithmProvider(&sha, BCRYPT_SHA256_ALGORITHM, nullptr, BCRYPT_ALG_HANDLE_HMAC_FLAG) < 0)
        throw wstring(L"无法初始化配对发现。");
    BYTE digest[32];
    BYTE label[] = "PadEar-Discover-v1";
    auto status = BCryptHash(sha, (PUCHAR)code.data(), ULONG(code.size()), label, sizeof(label) - 1,
                             digest, sizeof(digest));
    BCryptCloseAlgorithmProvider(sha, 0);
    if (status < 0) throw wstring(L"无法生成配对发现标识。");
    std::array<BYTE, 16> tag;
    std::copy_n(digest, tag.size(), tag.begin());
    return tag;
}

inline std::vector<ULONG> broadcastTargets(SOCKET socket) {
    std::vector<ULONG> targets;
    INTERFACE_INFO interfaces[64]{};
    DWORD bytes = 0;
    if (!WSAIoctl(socket, SIO_GET_INTERFACE_LIST, nullptr, 0, interfaces, sizeof(interfaces), &bytes, nullptr, nullptr)) {
        for (size_t i = 0; i < bytes / sizeof(INTERFACE_INFO); ++i) {
            auto& nic = interfaces[i];
            if (!(nic.iiFlags & IFF_UP) || (nic.iiFlags & IFF_LOOPBACK) ||
                nic.iiAddress.AddressIn.sin_family != AF_INET) continue;
            ULONG mask = nic.iiNetmask.AddressIn.sin_addr.s_addr;
            if (ntohl(mask) >= 0xfffffffeu) continue; // /31 and /32 have no directed broadcast.
            ULONG ip = nic.iiAddress.AddressIn.sin_addr.s_addr | ~mask;
            if (ip != INADDR_BROADCAST && std::find(targets.begin(), targets.end(), ip) == targets.end())
                targets.push_back(ip);
        }
    }
    targets.push_back(INADDR_BROADCAST);
    return targets;
}

#ifndef LOAD_LIBRARY_SEARCH_SYSTEM32
#define LOAD_LIBRARY_SEARCH_SYSTEM32 0x00000800
#endif

// Only load optional scheduling/network services from System32. Wine may expose stubs.
class SystemLibrary {
    HMODULE module = nullptr;
public:
    explicit SystemLibrary(PCWSTR name) {
        if (!GetProcAddress(GetModuleHandleW(L"ntdll.dll"), "wine_get_version"))
            module = LoadLibraryExW(name, nullptr, LOAD_LIBRARY_SEARCH_SYSTEM32);
    }
    SystemLibrary(const SystemLibrary&) = delete;
    ~SystemLibrary() { if (module) FreeLibrary(module); }

    template<typename Function> Function get(const char* name) const {
        if (!module) return nullptr;
        return reinterpret_cast<Function>(reinterpret_cast<void*>(GetProcAddress(module, name)));
    }
};

class AudioQos {
    struct Version { USHORT major, minor; };
    using CreateFn = BOOL (WINAPI*)(Version*, PHANDLE);
    using AddFn = BOOL (WINAPI*)(HANDLE, SOCKET, PSOCKADDR, DWORD, DWORD, UINT32*);
    using CloseFn = BOOL (WINAPI*)(HANDLE);
    static constexpr DWORD audioVideo = 3;          // QOSTrafficTypeAudioVideo
    static constexpr DWORD nonAdaptive = 0x00000002; // QOS_NON_ADAPTIVE_FLOW
    SystemLibrary library{L"qwave.dll"};
    HANDLE handle = nullptr;
    CloseFn close = library.get<CloseFn>("QOSCloseHandle");
public:
    explicit AudioQos(SOCKET socket) {
        auto create = library.get<CreateFn>("QOSCreateHandle");
        auto add = library.get<AddFn>("QOSAddSocketToFlow");
        Version version{1, 0};
        UINT32 flow = 0;
        HANDLE service = nullptr;
        if (create && add && close && create(&version, &service)) {
            if (add(service, socket, nullptr, audioVideo, nonAdaptive, &flow))
                handle = service;
            else close(service);
        }
    }
    ~AudioQos() { if (handle) close(handle); }
};

class LanSender final : public Sender {
    Socket sock;
    std::unique_ptr<AudioQos> qos;
    BCRYPT_ALG_HANDLE kdf = nullptr, aes = nullptr;
    BCRYPT_KEY_HANDLE key = nullptr;
    BYTE prefix[8]{};
    ULONG sequence = 0, acknowledged = 0;
    ULONGLONG lastAck = 0, nextPoll = 0;
    bool legacy = false;

    static void check(NTSTATUS result) {
        if (result < 0) throw wstring(L"Windows 加密服务不可用，错误码 ") +
            std::to_wstring(static_cast<ULONG>(result));
    }
    void setup(const std::string& code, BYTE* salt) {
        BYTE derived[16];
        check(BCryptOpenAlgorithmProvider(&kdf, BCRYPT_SHA256_ALGORITHM, nullptr,
                                          BCRYPT_ALG_HANDLE_HMAC_FLAG));
        check(BCryptDeriveKeyPBKDF2(kdf, (PUCHAR)code.data(), (ULONG)code.size(),
                                    salt, 16, 120000, derived, sizeof(derived), 0));
        check(BCryptOpenAlgorithmProvider(&aes, BCRYPT_AES_ALGORITHM, nullptr, 0));
        check(BCryptSetProperty(aes, BCRYPT_CHAINING_MODE, (PUCHAR)BCRYPT_CHAIN_MODE_GCM,
                                sizeof(BCRYPT_CHAIN_MODE_GCM), 0));
        auto result = BCryptGenerateSymmetricKey(aes, &key, nullptr, 0, derived, sizeof(derived), 0);
        SecureZeroMemory(derived, sizeof(derived));
        check(result);
        check(BCryptGenRandom(nullptr, prefix, sizeof(prefix), BCRYPT_USE_SYSTEM_PREFERRED_RNG));
    }
    void transmit(const void* plain, ULONG size) {
        BYTE packet[sizeof(Frame) + 28];
        if (++sequence >= 0x80000000u) throw wstring(L"本次会话已结束，请重新连接。");
        ULONG networkSeq = htonl(sequence);
        memcpy(packet, prefix, sizeof(prefix));
        memcpy(packet + 8, &networkSeq, 4);
        BCRYPT_AUTHENTICATED_CIPHER_MODE_INFO info;
        BCRYPT_INIT_AUTH_MODE_INFO(info);
        info.pbNonce = packet;
        info.cbNonce = 12;
        info.pbTag = packet + 12 + size;
        info.cbTag = 16;
        ULONG written = 0;
        check(BCryptEncrypt(key, (PUCHAR)plain, size, &info, nullptr, 0, packet + 12,
                            size, &written, 0));
        if (written != size) throw wstring(L"数据长度错误。");
        sock.write(packet, size + 28);
    }
    bool readAck(int timeoutMs) {
        BYTE packet[64], clear[4];
        int length = sock.read(packet, sizeof(packet), timeoutMs);
        if (length != 32 || memcmp(packet, prefix, 8) != 0) return false;
        ULONG value;
        memcpy(&value, packet + 8, 4);
        value = ntohl(value);
        if (!(value & 0x80000000u)) return false;
        ULONG number = value & 0x7fffffffu;
        if (number > sequence || number <= acknowledged) return false;
        BCRYPT_AUTHENTICATED_CIPHER_MODE_INFO info;
        BCRYPT_INIT_AUTH_MODE_INFO(info);
        info.pbNonce = packet;
        info.cbNonce = 12;
        info.pbTag = packet + 16;
        info.cbTag = 16;
        ULONG bytes = 0;
        if (BCryptDecrypt(key, packet + 12, 4, &info, nullptr, 0, clear, 4, &bytes, 0) < 0 ||
            bytes != 4 || memcmp(clear, "OK01", 4)) return false;
        acknowledged = number;
        lastAck = GetTickCount64();
        return true;
    }
public:
    ~LanSender() override {
        if (key) BCryptDestroyKey(key);
        if (aes) BCryptCloseAlgorithmProvider(aes, 0);
        if (kdf) BCryptCloseAlgorithmProvider(kdf, 0);
    }
    wstring open(const wstring& address, const std::string& code, const std::atomic_bool& cancel,
                 bool watching = false, USHORT port = 42868, ULONGLONG directUntil = 0) {
        sockaddr_in target{};
        target.sin_family = AF_INET;
        target.sin_port = htons(port);
        if (!address.empty() && InetPtonW(AF_INET, address.c_str(), &target.sin_addr) != 1)
            throw wstring(L"请填写安卓端显示的 IPv4 地址。");
        sock.openUdp();
        const auto tag = discoverTag(code);
        BYTE request[20] = {'P','E','D','1'}, response[64];
        memcpy(request + 4, tag.data(), tag.size());
        auto ask = [&](sockaddr_in to, bool old = false) {
            return sendto(sock.handle, old ? "PEQ1" : (char*)request, old ? 4 : sizeof(request),
                          0, (sockaddr*)&to, sizeof(to)) == (old ? 4 : 20);
        };
        auto receive = [&](bool unicast) {
            sockaddr_in from{};
            if (cancel || sock.read(response, sizeof(response), 200, &from) != 20 ||
                memcmp(response, "PES1", 4) || from.sin_port != target.sin_port ||
                (unicast && from.sin_addr.s_addr != target.sin_addr.s_addr)) return false;
            target = from;
            return true;
        };
        // Remain unconnected until we know the sender of PES1. Never broadcast PEQ1.
        bool found = !cancel && !address.empty() && ask(target) && receive(true);
        for (int round = 0; !found && !cancel && round < (watching ? 1 : 6); ++round) {
            if (directUntil) {
                // A Bluetooth offer names one endpoint. Do not broadcast or select another tablet.
                if (GetTickCount64() + 200 > directUntil) break;
                found = ask(target) && receive(true);
                continue;
            }
            bool sent = false;
            for (auto ip : broadcastTargets(sock.handle)) {
                auto to = target;
                to.sin_addr.s_addr = ip;
                if (ask(to)) sent = true;
            }
            found = sent && receive(false);
            if (!found && !address.empty() && !watching && !cancel) {
                // A manually addressed v1.0 receiver only understands PEQ1 and continuous PCM.
                legacy = found = ask(target, true) && receive(true);
            }
        }
        if (!found || cancel) throw wstring(L"未找到接收端，请检查配对码和局域网，或手动填写安卓地址。");
        if (connect(sock.handle, (sockaddr*)&target, sizeof(target)) != 0)
            throw wstring(L"无法连接这个地址，请检查网络。");
        qos = std::make_unique<AudioQos>(sock.handle);
        wchar_t actual[INET_ADDRSTRLEN]{};
        InetNtopW(AF_INET, &target.sin_addr, actual, ARRAYSIZE(actual));
        setup(code, response + 4);
        for (int i = 0; i < 5 && !cancel; ++i) {
            if (directUntil && GetTickCount64() >= directUntil) break;
            transmit("PLAY", 4);
            // Duplicate broadcasts may have queued additional PES1 replies. They are not retries.
            auto deadline = GetTickCount64() + 500;
            if (directUntil) deadline = std::min(deadline, directUntil);
            while (!cancel) {
                auto now = GetTickCount64();
                if (now >= deadline) break;
                if (readAck(int(std::min<ULONGLONG>(200, deadline - now)))) return actual;
            }
        }
        throw wstring(L"验证失败。请检查配对码以及安卓端的提示。");
    }
    bool supportsIdle() const override { return !legacy; }
    void checkLink(ULONGLONG timeout) {
        while (readAck(0)) {}
        if (GetTickCount64() - lastAck > timeout) throw wstring(L"接收端已离线。");
    }
    void push(const Frame& pcm) override {
        transmit(pcm.data(), sizeof(pcm));
        if (sequence % 10 == 0) checkLink(3300);
    }
    void idle() override {
        transmit("IDLE", 4);
        checkLink(3800);
    }
    void pollIdle() override {
        auto now = GetTickCount64();
        if (now < nextPoll) return;
        nextPoll = now + 50;
        checkLink(3800);
    }
    void finish() noexcept override {
        for (int i = 0; i < 3; ++i) {
            try { transmit("STOP", 4); } catch (const wstring&) { /* Best effort on disconnect. */ }
        }
    }
};

class BluetoothSender final : public Sender {
    Socket sock;
    OpusEncoder* encoder = nullptr;
    std::array<short, 1920> buffer{};
    size_t used = 0;
    static void connectDevice(Socket& sock, BTH_ADDR address, const std::atomic_bool& cancel) {
        SOCKADDR_BTH target{};
        target.addressFamily = AF_BTH;
        target.btAddr = address;
        target.serviceClassId = {0x7ba51bb4, 0x83c4, 0x4bbc,
            {0xb1, 0xa0, 0x4b, 0x86, 0xc3, 0x34, 0xc9, 0x21}};
        sock.handle = socket(AF_BTH, SOCK_STREAM, BTHPROTO_RFCOMM);
        if (sock.handle == INVALID_SOCKET) throw wstring(L"无法打开蓝牙，请检查适配器。");
        ULONG yes = 1;
        if (setsockopt(sock.handle, SOL_RFCOMM, SO_BTH_AUTHENTICATE, (char*)&yes, sizeof(yes)) ||
            setsockopt(sock.handle, SOL_RFCOMM, SO_BTH_ENCRYPT, (char*)&yes, sizeof(yes)))
            throw wstring(L"无法启用安全蓝牙连接，请检查系统配对。");
        DWORD timeout = 2000;
        setsockopt(sock.handle, SOL_SOCKET, SO_SNDTIMEO, (char*)&timeout, sizeof(timeout));
        u_long nonBlocking = 1;
        if (ioctlsocket(sock.handle, FIONBIO, &nonBlocking) != 0)
            throw wstring(L"无法配置蓝牙连接。");
        if (connect(sock.handle, (sockaddr*)&target, sizeof(target)) == SOCKET_ERROR) {
            int error = WSAGetLastError();
            if (error == WSAEWOULDBLOCK || error == WSAEINPROGRESS) {
                while (!cancel) {
                    fd_set writable, failed;
                    FD_ZERO(&writable);
                    FD_SET(sock.handle, &writable);
                    failed = writable;
                    timeval wait{0, 200000};
                    int ready = select(0, nullptr, &writable, &failed, &wait);
                    if (ready == 0) continue;
                    int size = sizeof(error);
                    if (ready < 0 || getsockopt(sock.handle, SOL_SOCKET, SO_ERROR, (char*)&error, &size) != 0)
                        error = WSAGetLastError();
                    else if (!error && FD_ISSET(sock.handle, &failed))
                        error = WSAECONNREFUSED;
                    break;
                }
            }
            if (cancel) return;
            if (error) throw wstring(L"蓝牙连接失败，请先在安卓端选择这台电脑。错误码 ") +
                std::to_wstring(error);
        }
        if (cancel) return;
        nonBlocking = 0;
        if (ioctlsocket(sock.handle, FIONBIO, &nonBlocking) != 0)
            throw wstring(L"无法恢复蓝牙传输模式。");
    }
public:
    explicit BluetoothSender(Socket& connected) {
        int error;
        encoder = opus_encoder_create(48000, 2, OPUS_APPLICATION_RESTRICTED_LOWDELAY, &error);
        if (!encoder || opus_encoder_ctl(encoder, OPUS_SET_BITRATE(128000)) != OPUS_OK) {
            if (encoder) opus_encoder_destroy(encoder);
            throw wstring(L"无法启动 Opus 编码器。");
        }
        std::swap(sock.handle, connected.handle);
    }
    ~BluetoothSender() override { if (encoder) opus_encoder_destroy(encoder); }

    // Separate the byte protocol from RFCOMM so fragmented replies and handoffs can be tested over TCP.
    static std::unique_ptr<LanSender> negotiate(Socket& stream, const std::atomic_bool& cancel,
                                               const OnPair& onPair, bool& retryLegacy) {
        auto deadline = GetTickCount64() + 4000;
        char reply[4];
        stream.write("PEA2", 4);
        retryLegacy = true;
        stream.readExact(reply, 4, deadline, cancel);
        retryLegacy = false;
        if (!memcmp(reply, "OK01", 4)) return {};
        if (memcmp(reply, "OK02", 4)) throw wstring(L"请使用配套的声桥接收端。");
        BYTE length, tail[3];
        stream.readExact(&length, 1, deadline, cancel);
        if (length >= INET_ADDRSTRLEN) throw wstring(L"无效的蓝牙配对地址。");
        std::string ip(length, 0);
        stream.readExact(ip.data(), length, deadline, cancel);
        stream.readExact(tail, 3, deadline, cancel);
        USHORT port = (tail[0] << 8) | tail[1];
        if (tail[2] > 12) throw wstring(L"无效的蓝牙配对信息。");
        std::string code(tail[2], 0);
        stream.readExact(code.data(), tail[2], deadline, cancel);
        wstring address(ip.begin(), ip.end());
        IN_ADDR parsed{};
        if (port && validCode(code) && ip.find('\0') == std::string::npos &&
            InetPtonW(AF_INET, address.c_str(), &parsed) == 1 && parsed.s_addr != INADDR_ANY &&
            parsed.s_addr != INADDR_BROADCAST) {
            onPair(address, code);
            auto lan = std::make_unique<LanSender>();
            try {
                lan->open(address, code, cancel, false, port, GetTickCount64() + 2000);
            } catch (const wstring&) {
                lan.reset();
            }
            if (lan && !cancel) {
                stream.write("W", 1);
                return lan;
            }
        }
        if (!cancel) stream.write("B", 1);
        return {};
    }

    static std::unique_ptr<LanSender> open(Socket& sock, BTH_ADDR address, const std::atomic_bool& cancel,
                                          const OnPair& onPair) {
        connectDevice(sock, address, cancel);
        if (cancel) return {};
        bool retryLegacy = false;
        try {
            return negotiate(sock, cancel, onPair, retryLegacy);
        } catch (const wstring&) {
            // Pre-1.2 receivers close an unrecognised hello instead of sending OK01.
            if (!retryLegacy || cancel) throw;
            sock.close();
            connectDevice(sock, address, cancel);
            if (cancel) return {};
            sock.write("PEA1", 4);
            char reply[4];
            sock.readExact(reply, 4, GetTickCount64() + 4000, cancel);
            if (memcmp(reply, "OK01", 4)) throw wstring(L"请使用配套的声桥接收端。");
        }
        return {};
    }
    void idle() override {
        used = 0;
        buffer.fill(0);
        // Android releases the decoder on idle. Start the next talkspurt with fresh state too.
        opus_encoder_ctl(encoder, OPUS_RESET_STATE);
        const BYTE empty[2]{};
        sock.write(empty, sizeof(empty));
    }
    void push(const Frame& pcm) override {
        memcpy(buffer.data() + used, pcm.data(), sizeof(pcm));
        used += pcm.size();
        if (used != buffer.size()) return;
        used = 0;
        BYTE bytes[1277];
        int count = opus_encode(encoder, buffer.data(), 960, bytes + 2, 1275);
        if (count <= 0) throw wstring(L"音频编码失败。");
        bytes[0] = BYTE(count >> 8);
        bytes[1] = BYTE(count);
        sock.write(bytes, count + 2);
    }
};
