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
#include <array>
#include <atomic>
#include <cstring>
#include <memory>
#include <string>

using std::wstring;
using Frame = std::array<short, 480>; // 240 stereo samples, little endian PCM16
static_assert(sizeof(Frame) == 960);

struct Socket {
    SOCKET handle = INVALID_SOCKET;
    Socket() = default;
    Socket(const Socket&) = delete;
    ~Socket() { if (handle != INVALID_SOCKET) closesocket(handle); }
    void write(const void* data, int size) {
        const char* p = static_cast<const char*>(data);
        while (size > 0) {
            int sent = send(handle, p, size, 0);
            if (sent <= 0) throw wstring(L"发送中断，请检查连接并重新开始。");
            size -= sent;
            p += sent;
        }
    }
    int read(void* data, int capacity, int timeoutMs) {
        fd_set readSet;
        FD_ZERO(&readSet);
        FD_SET(handle, &readSet);
        timeval timeout{timeoutMs / 1000, (timeoutMs % 1000) * 1000};
        int ready = select(0, &readSet, nullptr, nullptr, &timeout);
        if (ready < 0) throw wstring(L"等待接收端回复失败，错误码 ") + std::to_wstring(WSAGetLastError());
        if (ready == 0) return 0;
        int len = recv(handle, static_cast<char*>(data), capacity, 0);
        if (len <= 0) throw wstring(L"未收到回复，请确认安卓端已开始接收。");
        return len;
    }
};

class Sender {
public:
    virtual void push(const Frame& pcm) = 0;
    virtual void finish() noexcept {}
    virtual ~Sender() = default;
};

class LanSender final : public Sender {
    Socket sock;
    BCRYPT_ALG_HANDLE kdf = nullptr, aes = nullptr;
    BCRYPT_KEY_HANDLE key = nullptr;
    BYTE prefix[8]{};
    ULONG sequence = 0, acknowledged = 0;
    ULONGLONG lastAck = 0;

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
    void open(const wstring& address, const std::string& code, const std::atomic_bool& cancel) {
        sockaddr_in target{};
        target.sin_family = AF_INET;
        target.sin_port = htons(42868);
        if (InetPtonW(AF_INET, address.c_str(), &target.sin_addr) != 1)
            throw wstring(L"请填写安卓端显示的 IPv4 地址。");
        sock.handle = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
        if (sock.handle == INVALID_SOCKET) throw wstring(L"无法创建局域网连接。");
        // A phone which is still starting may return ICMP Port Unreachable. Allow retries.
        BOOL off = FALSE;
        DWORD returned = 0;
        WSAIoctl(sock.handle, SIO_UDP_CONNRESET, &off, sizeof(off), nullptr, 0, &returned, nullptr, nullptr);
        if (connect(sock.handle, (sockaddr*)&target, sizeof(target)) != 0)
            throw wstring(L"无法连接这个地址，请检查网络。");
        BYTE response[64];
        bool found = false;
        for (int i = 0; i < 6 && !cancel; ++i) {
            sock.write("PEQ1", 4);
            if (sock.read(response, sizeof(response), 400) == 20 && !memcmp(response, "PES1", 4)) {
                found = true;
                break;
            }
        }
        if (!found) throw wstring(L"找不到接收端。请检查地址、同一局域网及访客网络隔离。");
        setup(code, response + 4);
        for (int i = 0; i < 5 && !cancel; ++i) {
            transmit("PLAY", 4);
            if (readAck(500)) return;
        }
        throw wstring(L"验证失败。请检查本次连接码以及安卓端的提示。");
    }
    void push(const Frame& pcm) override {
        transmit(pcm.data(), sizeof(pcm));
        if (sequence % 10 == 0) {
            readAck(0);
            if (GetTickCount64() - lastAck > 3300)
                throw wstring(L"接收端已离线，请在安卓端重新开始接收。");
        }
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
public:
    ~BluetoothSender() override { if (encoder) opus_encoder_destroy(encoder); }
    void open(BTH_ADDR address, const std::atomic_bool& cancel) {
        SOCKADDR_BTH target{};
        target.addressFamily = AF_BTH;
        target.btAddr = address;
        target.serviceClassId = {0x7ba51bb4, 0x83c4, 0x4bbc,
            {0xb1, 0xa0, 0x4b, 0x86, 0xc3, 0x34, 0xc9, 0x21}};
        sock.handle = socket(AF_BTH, SOCK_STREAM, BTHPROTO_RFCOMM);
        if (sock.handle == INVALID_SOCKET) throw wstring(L"无法打开蓝牙，请检查适配器。");
        ULONG yes = 1;
        setsockopt(sock.handle, SOL_RFCOMM, SO_BTH_AUTHENTICATE, (char*)&yes, sizeof(yes));
        setsockopt(sock.handle, SOL_RFCOMM, SO_BTH_ENCRYPT, (char*)&yes, sizeof(yes));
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
        sock.write("PEA1", 4);
        char reply[4];
        const auto started = GetTickCount64();
        for (int count = 0; count < 4;) {
            if (cancel) return;
            if (GetTickCount64() - started >= 4000) throw wstring(L"蓝牙接收端没有响应。");
            count += sock.read(reply + count, 4 - count, 200);
        }
        if (memcmp(reply, "OK01", 4)) throw wstring(L"请使用配套的声桥接收端。");
        int error;
        encoder = opus_encoder_create(48000, 2, OPUS_APPLICATION_AUDIO, &error);
        if (!encoder || opus_encoder_ctl(encoder, OPUS_SET_BITRATE(128000)) != OPUS_OK)
            throw wstring(L"无法启动 Opus 编码器。");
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
