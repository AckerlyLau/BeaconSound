#pragma once
#include "transport.hpp"
#include <wincrypt.h>
#include <vector>

inline bool validCode(const std::string& code) {
    return code.size() == 12 && code.find_first_not_of("ABCDEFGHJKLMNPQRSTUVWXYZ23456789") == std::string::npos;
}

// Only persist a code that has completed the encrypted handshake. DPAPI defaults to this user.
inline bool saveCode(PCWSTR path, const std::string& code) {
    if (code.empty()) {
        auto result = RegDeleteKeyValueW(HKEY_CURRENT_USER, path, L"SavedCode");
        return result == ERROR_SUCCESS || result == ERROR_FILE_NOT_FOUND || result == ERROR_PATH_NOT_FOUND;
    }
    if (!validCode(code)) return false;
    DATA_BLOB plain{DWORD(code.size()), (BYTE*)code.data()}, encrypted{};
    if (!CryptProtectData(&plain, nullptr, nullptr, nullptr, nullptr, CRYPTPROTECT_UI_FORBIDDEN, &encrypted))
        return false;
    auto result = RegSetKeyValueW(HKEY_CURRENT_USER, path, L"SavedCode", REG_BINARY,
                                  encrypted.pbData, encrypted.cbData);
    LocalFree(encrypted.pbData);
    return result == ERROR_SUCCESS;
}

inline std::string loadCode(PCWSTR path) {
    DWORD size = 0;
    if (RegGetValueW(HKEY_CURRENT_USER, path, L"SavedCode", RRF_RT_REG_BINARY, nullptr, nullptr, &size)
        != ERROR_SUCCESS || !size || size > 65536) return {};
    std::vector<BYTE> bytes(size);
    if (RegGetValueW(HKEY_CURRENT_USER, path, L"SavedCode", RRF_RT_REG_BINARY, nullptr, bytes.data(), &size)
        != ERROR_SUCCESS) return {};
    DATA_BLOB encrypted{size, bytes.data()}, plain{};
    if (!CryptUnprotectData(&encrypted, nullptr, nullptr, nullptr, nullptr, CRYPTPROTECT_UI_FORBIDDEN, &plain))
        return {};
    std::string code;
    if (plain.cbData == 12) code.assign((char*)plain.pbData, plain.cbData);
    SecureZeroMemory(plain.pbData, plain.cbData);
    LocalFree(plain.pbData);
    return validCode(code) ? code : std::string{};
}
