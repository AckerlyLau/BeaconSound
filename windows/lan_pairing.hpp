#pragma once
#include "transport.hpp"

struct Tablet { wstring name, address; };

inline wstring deviceName(const BYTE* field, int size) {
    if (size < 2 || size > 49 || field[0] != size - 1) return {};
    wchar_t name[48];
    int len = MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, (const char*)field + 1, size - 1, name, 48);
    for (int i = 0; i < len; ++i)
        if (iswcntrl(name[i]) || (name[i] >= 0x202a && name[i] <= 0x202e)) return {};
    return wstring(name, len);
}

inline std::vector<Tablet> searchTablets(const std::atomic_bool& cancel,
                                         std::vector<ULONG> targets = {}) {
    Socket sock;
    sock.openUdp();
    sockaddr_in to{};
    to.sin_family = AF_INET;
    to.sin_port = htons(42868);
    if (targets.empty()) targets = broadcastTargets(sock.handle);
    for (auto ip : targets) {
        to.sin_addr.s_addr = ip;
        sendto(sock.handle, "PEB1", 4, 0, (sockaddr*)&to, sizeof(to));
    }
    std::vector<Tablet> found;
    const auto until = GetTickCount64() + 800;
    while (!cancel && GetTickCount64() < until) {
        BYTE data[54];
        sockaddr_in from{};
        int len = sock.read(data, sizeof(data), 80, &from);
        if (len < 6 || memcmp(data, "PEB2", 4) || from.sin_port != to.sin_port) continue;
        auto name = deviceName(data + 4, len - 4);
        wchar_t ip[INET_ADDRSTRLEN];
        if (name.empty() || !InetNtopW(AF_INET, &from.sin_addr, ip, ARRAYSIZE(ip))) continue;
        if (std::none_of(found.begin(), found.end(), [&](const Tablet& t) { return t.address == ip; }))
            found.push_back({name, ip});
    }
    return found;
}

class PairExchange {
    BCRYPT_ALG_HANDLE ec = nullptr, sha = nullptr, hmac = nullptr, aes = nullptr;
    BCRYPT_KEY_HANDLE local = nullptr, remote = nullptr, key = nullptr;
    BCRYPT_SECRET_HANDLE secret = nullptr;
    struct PublicBlob {
        BCRYPT_ECCKEY_BLOB header{BCRYPT_ECDH_PUBLIC_P256_MAGIC, 32};
        BYTE xy[64];
    };
    static void check(NTSTATUS status) {
        if (status < 0) throw wstring(L"配对验证失败，请确认两端版本并重新配对。");
    }
    // A fresh request, key pair and nonce per attempt. Retries reuse the same PEP1 bytes.
    BYTE hello[125]{'P','E','P','1'};
    BYTE poll[12]{'P','E','P','W'};

    void prepare() {
        check(BCryptOpenAlgorithmProvider(&ec, BCRYPT_ECDH_P256_ALGORITHM, nullptr, 0));
        check(BCryptGenerateKeyPair(ec, &local, 256, 0));
        check(BCryptFinalizeKeyPair(local, 0));
        PublicBlob blob;
        ULONG size = 0;
        check(BCryptExportKey(local, nullptr, BCRYPT_ECCPUBLIC_BLOB, (PUCHAR)&blob, sizeof(blob), &size, 0));
        if (size != sizeof(blob)) throw wstring(L"配对公钥长度错误。");
        check(BCryptGenRandom(nullptr, hello + 4, 8, BCRYPT_USE_SYSTEM_PREFERRED_RNG));
        memcpy(poll + 4, hello + 4, 8);
        memcpy(hello + 12, blob.xy, 64);
        wchar_t name[MAX_COMPUTERNAME_LENGTH + 1];
        DWORD count = ARRAYSIZE(name);
        if (GetComputerNameW(name, &count))
            hello[76] = BYTE(WideCharToMultiByte(CP_UTF8, 0, name, count, (char*)hello + 77, 48, nullptr, nullptr));
        if (!hello[76]) {
            memcpy(hello + 77, "Windows", 7);
            hello[76] = 7;
        }
    }

    wstring agree(const BYTE* xy) {
        PublicBlob blob;
        memcpy(blob.xy, xy, 64);
        check(BCryptImportKeyPair(ec, nullptr, BCRYPT_ECCPUBLIC_BLOB, &remote, (PUCHAR)&blob, sizeof(blob), 0));
        check(BCryptSecretAgreement(local, remote, &secret, 0));
        check(BCryptOpenAlgorithmProvider(&sha, BCRYPT_SHA256_ALGORITHM, nullptr, 0));
        check(BCryptOpenAlgorithmProvider(&hmac, BCRYPT_SHA256_ALGORITHM, nullptr, BCRYPT_ALG_HANDLE_HMAC_FLAG));
        check(BCryptOpenAlgorithmProvider(&aes, BCRYPT_AES_ALGORITHM, nullptr, 0));
        check(BCryptSetProperty(aes, BCRYPT_CHAINING_MODE, (PUCHAR)BCRYPT_CHAIN_MODE_GCM,
                                sizeof(BCRYPT_CHAIN_MODE_GCM), 0));

        constexpr char sasLabel[] = "PadEar-Pair-SAS-v1", keyLabel[] = "PadEar-Pair-Key-v1";
        static_assert(sizeof(sasLabel) == sizeof(keyLabel));
        constexpr size_t offset = sizeof(sasLabel) - 1;
        BYTE input[offset + 136], digest[32];
        memcpy(input, sasLabel, offset);
        memcpy(input + offset, hello + 4, 72);
        memcpy(input + offset + 72, xy, 64);
        check(BCryptHash(sha, nullptr, 0, input, sizeof(input), digest, 32));
        ULONG number;
        memcpy(&number, digest, 4);
        wchar_t digits[5];
        swprintf(digits, 5, L"%04lu", ntohl(number) % 10000);

        BYTE shared[32];
        ULONG size = 0;
        check(BCryptDeriveKey(secret, BCRYPT_KDF_RAW_SECRET, nullptr, shared, 32, &size, 0));
        if (size != 32) throw wstring(L"配对密钥长度错误。");
        // RAW_SECRET is little endian in CNG. JCA uses the 32-byte big-endian field element.
        std::reverse(shared, shared + 32);
        memcpy(input, keyLabel, offset);
        auto result = BCryptHash(hmac, shared, 32, input, sizeof(input), digest, 32);
        SecureZeroMemory(shared, sizeof(shared));
        if (result >= 0) result = BCryptGenerateSymmetricKey(aes, &key, nullptr, 0, digest, 16, 0);
        SecureZeroMemory(digest, sizeof(digest));
        check(result);
        return digits;
    }

    std::string decrypt(BYTE* packet) {
        BYTE nonce[12]{}, clear[12];
        memcpy(nonce, hello + 4, 8);
        nonce[11] = 1;
        BCRYPT_AUTHENTICATED_CIPHER_MODE_INFO info;
        BCRYPT_INIT_AUTH_MODE_INFO(info);
        info.pbNonce = nonce;
        info.cbNonce = 12;
        info.pbAuthData = packet;
        info.cbAuthData = 12;
        info.pbTag = packet + 25;
        info.cbTag = 16;
        ULONG written = 0;
        check(BCryptDecrypt(key, packet + 13, 12, &info, nullptr, 0, clear, sizeof(clear), &written, 0));
        std::string code((char*)clear, sizeof(clear));
        SecureZeroMemory(clear, sizeof(clear));
        if (written != 12 || !validCode(code)) throw wstring(L"配对信息无效。");
        return code;
    }
public:
    PairExchange() = default;
    PairExchange(const PairExchange&) = delete;
    ~PairExchange() {
        if (secret) BCryptDestroySecret(secret);
        for (auto k : {key, remote, local}) if (k) BCryptDestroyKey(k);
        for (auto alg : {ec, sha, hmac, aes}) if (alg) BCryptCloseAlgorithmProvider(alg, 0);
    }

    std::string request(const wstring& address, const std::atomic_bool& cancel,
                        const std::function<void(const wstring&)>& showDigits) {
        Socket sock;
        sock.openUdp();
        sockaddr_in target{};
        target.sin_family = AF_INET;
        target.sin_port = htons(42868);
        if (InetPtonW(AF_INET, address.c_str(), &target.sin_addr) != 1 ||
            target.sin_addr.s_addr == INADDR_BROADCAST || target.sin_addr.s_addr == INADDR_ANY ||
            connect(sock.handle, (sockaddr*)&target, sizeof(target)) != 0)
            throw wstring(L"请填写平板的 IPv4 地址。");
        prepare();
        ULONGLONG until = GetTickCount64() + 3500, next = 0;
        while (!cancel && GetTickCount64() < until) {
            if (GetTickCount64() >= next) {
                if (key) sock.write(poll, sizeof(poll));
                else sock.write(hello, 77 + hello[76]);
                next = GetTickCount64() + 500;
            }
            BYTE packet[126];
            int len = sock.read(packet, sizeof(packet), 100);
            if (len < 13 || memcmp(packet + 4, hello + 4, 8)) continue;
            if (!key && len >= 78 && !memcmp(packet, "PEP2", 4) &&
                !deviceName(packet + 76, len - 76).empty()) {
                showDigits(agree(packet + 12));
                until = GetTickCount64() + 45000;
                next = 0;
            } else if (!memcmp(packet, "PEP3", 4)) {
                if (len == 13 && !packet[12]) throw wstring(L"平板已拒绝请求或配对已超时。");
                if (key && len == 41 && packet[12] == 1) return decrypt(packet);
            }
        }
        throw wstring(key ? L"配对超时，请重新请求。" : L"平板未响应，请检查地址并在平板上开始接收。");
    }
};
