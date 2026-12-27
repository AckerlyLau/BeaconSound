#include "capture.hpp"
#include "pairing.hpp"
#include "lan_pairing.hpp"
#include <commctrl.h>
#include <shellapi.h>
#include <thread>

namespace {
constexpr UINT READY = WM_APP + 1, DONE = WM_APP + 2, TRAY = WM_APP + 3;
constexpr UINT WATCHING = WM_APP + 4, PAIRED = WM_APP + 5, IDLE_STATE = WM_APP + 6;
constexpr UINT TABLETS = WM_APP + 7, SHOW_SAS = WM_APP + 8, UPGRADED = WM_APP + 9;
const UINT taskbarCreated = RegisterWindowMessageW(L"TaskbarCreated");
const UINT showWindowMessage = RegisterWindowMessageW(L"PadEarShowWindow");
constexpr int LAN = 101, BT = 102, GO = 103, TEST = 104, REFRESH = 105;
constexpr int AUTOSTART = 109, CLOSE_TO_TRAY = 110, OPEN = 111, QUIT = 112;
constexpr int AUDIO_OUTPUT = 113, AUDIO_REFRESH = 114, AUDIO_GUIDE = 115;
constexpr int REMEMBER = 116, AUTO_CONNECT = 117, IDLE_RELEASE = 118;
constexpr int SEARCH = 119, REQUEST = 120;
constexpr int clientWidth = 620;
constexpr wchar_t windowTitle[] = L"声桥 PadEar v" PADEAR_VERSION;
constexpr wchar_t headphonesOnly[] = L"（仅耳机出声）";
constexpr wchar_t runKey[] = L"Software\\Microsoft\\Windows\\CurrentVersion\\Run";
constexpr COLORREF navy = RGB(17,45,52), green = RGB(0,103,85), mint = RGB(134,242,201),
    paper = RGB(244,247,246), white = RGB(255,255,255), muted = RGB(76,98,102);
HWND search, request, rememberBox, autoBox, idleBox;
HWND mainWindow, ip, password, ipLabel, passwordLabel, paired, btLabel, btTip, refresh,
     go, test, lan, bt, status, startupBox, closeBox, audioOutput, audioRefresh, audioHint;
std::vector<AudioEndpoint> virtualDevices;
HANDLE routeIdle;
NOTIFYICONDATAW tray{};
bool trayAdded = false;
HFONT regular, bold, heading, large;
HBRUSH background, field;
bool bluetooth = false, running = false, streaming = false, closing = false;
bool watching = false, sleeping = false, pairing = false, upgraded = false;
std::atomic_bool cancel(false), testTone(false), autoConnect(true);
std::atomic_int peak(0);
std::thread worker;
int dpi = 96;
int px(int units) { return MulDiv(units, dpi, 96); }

HFONT font(int size, int weight) {
    return CreateFontW(-px(size), 0, 0, 0, weight, FALSE, FALSE, FALSE, DEFAULT_CHARSET,
        OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS, CLEARTYPE_QUALITY,
        DEFAULT_PITCH | FF_DONTCARE, L"Microsoft YaHei UI");
}
HWND control(const wchar_t* kind, const wchar_t* title, DWORD style,
             int x, int y, int w, int h, int id = 0, HFONT face = nullptr, DWORD ext = 0) {
    HWND handle = CreateWindowExW(ext, kind, title, WS_VISIBLE | WS_CHILD | style,
        px(x), px(y), px(w), px(h), mainWindow, (HMENU)(INT_PTR)id, GetModuleHandle(nullptr), nullptr);
    SendMessage(handle, WM_SETFONT, (WPARAM)(face ? face : regular), TRUE);
    return handle;
}
HWND button(int id, const wchar_t* text, int x, int y, int width, int height) {
    return control(L"BUTTON", text, BS_OWNERDRAW | WS_TABSTOP, x, y, width, height, id, bold);
}
void message(const wstring& text) { SetWindowTextW(status, text.c_str()); }
void restoreWindow() {
    ShowWindow(mainWindow, SW_SHOW);
    ShowWindow(mainWindow, SW_RESTORE);
    SetForegroundWindow(mainWindow);
}
bool checked(HWND box) { return SendMessageW(box, BM_GETCHECK, 0, 0) == BST_CHECKED; }
void setChecked(HWND box, bool value) {
    SendMessageW(box, BM_SETCHECK, value ? BST_CHECKED : BST_UNCHECKED, 0);
}
bool readFlag(PCWSTR name) {
    DWORD value = 1, size = sizeof(value);
    return RegGetValueW(HKEY_CURRENT_USER, preferences, name, RRF_RT_REG_DWORD, nullptr,
                        &value, &size) != ERROR_SUCCESS || value != 0;
}
bool saveFlag(PCWSTR name, HWND box) {
    DWORD value = checked(box);
    if (RegSetKeyValueW(HKEY_CURRENT_USER, preferences, name, REG_DWORD, &value, sizeof(value)) == ERROR_SUCCESS)
        return true;
    setChecked(box, !value);
    message(L"无法保存设置，请检查系统权限。");
    return false;
}
wstring executablePath(HANDLE process = nullptr) {
    wstring path(32768, L'\0');
    DWORD length = DWORD(path.size());
    if (process) {
        if (!QueryFullProcessImageNameW(process, 0, path.data(), &length)) return {};
    } else length = GetModuleFileNameW(nullptr, path.data(), length);
    if (!length || length >= path.size()) return {};
    path.resize(length);
    return path;
}
wstring startupCommand() {
    auto path = executablePath();
    if (path.empty()) return {};
    return L"\"" + path + L"\" --minimized";
}
void syncStartup() {
    const auto command = startupCommand();
    wstring value(command.size() + 1, L'\0');
    DWORD bytes = DWORD(value.size() * sizeof(wchar_t));
    setChecked(startupBox, !command.empty() &&
        RegGetValueW(HKEY_CURRENT_USER, runKey, L"PadEar", RRF_RT_REG_SZ, nullptr,
                     value.data(), &bytes) == ERROR_SUCCESS && !_wcsicmp(command.c_str(), value.c_str()));
}
void setStartup(bool enabled) {
    auto command = startupCommand();
    LSTATUS result = ERROR_INVALID_DATA;
    if (!enabled) result = RegDeleteKeyValueW(HKEY_CURRENT_USER, runKey, L"PadEar");
    else if (!command.empty())
        result = RegSetKeyValueW(HKEY_CURRENT_USER, runKey, L"PadEar", REG_SZ, command.c_str(),
                                 DWORD((command.size() + 1) * sizeof(wchar_t)));
    syncStartup();
    if (result != ERROR_SUCCESS && (enabled || result != ERROR_FILE_NOT_FOUND)) {
        restoreWindow();
        message(L"无法更改开机自启设置，请检查系统权限。");
    }
}
void updateTray() {
    auto tip = !running ? L"声桥 PadEar · 待机" : cancel ? L"声桥 PadEar · 正在停止" :
               watching ? L"声桥 PadEar · 等待接收端上线" :
               sleeping ? L"声桥 PadEar · 电脑静音中（已释放耳机）" :
               streaming ? L"声桥 PadEar · 正在发送" : L"声桥 PadEar · 正在连接";
    lstrcpynW(tray.szTip, tip, ARRAYSIZE(tray.szTip));
    if (trayAdded && Shell_NotifyIconW(NIM_MODIFY, &tray)) return;
    trayAdded = Shell_NotifyIconW(NIM_ADD, &tray);
    if (trayAdded) KillTimer(mainWindow, 2);
    else SetTimer(mainWindow, 2, 2000, nullptr);
}
void trayMenu() {
    syncStartup();
    HMENU menu = CreatePopupMenu();
    if (!menu) return;
    AppendMenuW(menu, MF_STRING, OPEN, L"打开声桥 PadEar");
    SetMenuDefaultItem(menu, OPEN, FALSE);
    AppendMenuW(menu, MF_SEPARATOR, 0, nullptr);
    const bool wasRunning = running;
    wchar_t action[32];
    GetWindowTextW(go, action, ARRAYSIZE(action));
    AppendMenuW(menu, IsWindowEnabled(go) ? MF_ENABLED : MF_GRAYED, GO, action);
    AppendMenuW(menu, checked(autoBox) ? MF_CHECKED : MF_UNCHECKED, AUTO_CONNECT, L"启动时自动连接 / 断线重连");
    AppendMenuW(menu, checked(startupBox) ? MF_CHECKED : MF_UNCHECKED, AUTOSTART, L"开机自启");
    AppendMenuW(menu, MF_SEPARATOR, 0, nullptr);
    AppendMenuW(menu, MF_STRING, QUIT, L"退出");
    POINT point;
    GetCursorPos(&point);
    SetForegroundWindow(mainWindow);
    UINT choice = TrackPopupMenuEx(menu, TPM_RETURNCMD | TPM_NONOTIFY | TPM_RIGHTBUTTON,
                                   point.x, point.y, mainWindow, nullptr);
    DestroyMenu(menu);
    PostMessageW(mainWindow, WM_NULL, 0, 0);
    if (choice && (choice != GO || wasRunning == running))
        SendMessageW(mainWindow, WM_COMMAND, choice, 0);
}
wstring entry(HWND input) {
    wchar_t text[128] = {};
    GetWindowTextW(input, text, 128);
    if (input == ip) {
        const wchar_t *first = text, *last = text + wcslen(text);
        while (first < last && iswspace(*first)) ++first;
        while (last > first && iswspace(last[-1])) --last;
        return wstring(first, last);
    }
    wstring result;
    for (wchar_t c : wstring(text)) if (!iswspace(c) && c != L'-') result += wchar_t(towupper(c));
    return result;
}
void fill(HDC dc, RECT rect, COLORREF color) {
    SetDCBrushColor(dc, color);
    FillRect(dc, &rect, (HBRUSH)GetStockObject(DC_BRUSH));
}
void drawOutput(const DRAWITEMSTRUCT& item) {
    if (item.itemID == UINT(-1)) return;
    const auto length = SendMessageW(item.hwndItem, CB_GETLBTEXTLEN, item.itemID, 0);
    if (length <= 0) return;
    wstring label(length + 1, L'\0');
    SendMessageW(item.hwndItem, CB_GETLBTEXT, item.itemID, (LPARAM)label.data());
    HDC dc = item.hDC;
    RECT r = item.rcItem;
    const bool selected = item.itemState & ODS_SELECTED;
    const bool disabled = item.itemState & ODS_DISABLED;
    const int saved = SaveDC(dc);
    SelectObject(dc, regular);
    fill(dc, r, disabled ? paper : selected ? GetSysColor(COLOR_HIGHLIGHT) : white);
    SetTextColor(dc, disabled ? muted : selected ? GetSysColor(COLOR_HIGHLIGHTTEXT) : navy);
    SetBkMode(dc, TRANSPARENT);
    InflateRect(&r, -px(4), 0);
    const UINT style = DT_SINGLELINE | DT_VCENTER | DT_NOPREFIX;
    SIZE size{};
    GetTextExtentPoint32W(dc, label.c_str(), int(length), &size);
    if (item.itemID < virtualDevices.size() && size.cx > r.right - r.left) {
        // Keep the mode readable even when the driver supplies a long manufacturer name.
        GetTextExtentPoint32W(dc, headphonesOnly, lstrlenW(headphonesOnly), &size);
        RECT suffix = r;
        r.right -= size.cx;
        suffix.left = r.right;
        DrawTextW(dc, headphonesOnly, -1, &suffix, style);
        label.resize(length - lstrlenW(headphonesOnly));
    }
    DrawTextW(dc, label.c_str(), -1, &r, style | DT_END_ELLIPSIS);
    if (item.itemState & ODS_FOCUS) DrawFocusRect(dc, &item.rcItem);
    RestoreDC(dc, saved);
}
void drawButton(DRAWITEMSTRUCT& item) {
    HDC dc = item.hDC;
    RECT r = item.rcItem;
    fill(dc, r, paper);
    bool primary = item.CtlID == GO;
    bool selected = bluetooth ? item.CtlID == BT : item.CtlID == LAN;
    bool disabled = (item.itemState & ODS_DISABLED) != 0;
    COLORREF color = primary ? green : selected ? RGB(202,241,228) : RGB(227,234,233);
    if (disabled && !selected) color = RGB(224,232,230);
    if (item.itemState & ODS_SELECTED) color = primary ? navy : RGB(175,222,208);
    SelectObject(dc, GetStockObject(NULL_PEN));
    SelectObject(dc, GetStockObject(DC_BRUSH));
    SetDCBrushColor(dc, color);
    RoundRect(dc, r.left, r.top, r.right, r.bottom, px(16), px(16));
    SetBkMode(dc, TRANSPARENT);
    SetTextColor(dc, disabled && !selected ? RGB(108,125,128) : primary ? white : selected ? green : navy);
    SelectObject(dc, bold);
    wchar_t caption[128];
    GetWindowTextW(item.hwndItem, caption, 128);
    DrawTextW(dc, caption, -1, &r, DT_SINGLELINE | DT_CENTER | DT_VCENTER);
    if (item.itemState & ODS_FOCUS) {
        InflateRect(&r, -4, -4);
        DrawFocusRect(dc, &r);
    }
}
void paint() {
    PAINTSTRUCT ps;
    HDC dc = BeginPaint(mainWindow, &ps);
    RECT bounds;
    GetClientRect(mainWindow, &bounds);
    fill(dc, bounds, paper);
    fill(dc, {0,0,bounds.right,px(92)}, navy);
    SetBkMode(dc, TRANSPARENT);
    SetTextColor(dc, white);
    SelectObject(dc, heading);
    TextOutW(dc, px(29), px(15), L"声桥  PadEar", lstrlenW(L"声桥  PadEar"));
    SetTextColor(dc, RGB(188,221,214));
    SelectObject(dc, regular);
    const wchar_t* info = L"Windows 音频发送端  ·  v" PADEAR_VERSION L"  /  48 kHz 立体声";
    TextOutW(dc, px(30), px(55), info, lstrlenW(info));
    const int bars[] = {5, 13, 22, 10, 6};
    for (int i = 0; i < 5; i++) {
        int x = clientWidth - 85 + i * 12;
        int amplitude = streaming ? std::max(2, int(bars[i] * std::sqrt(peak.load() / 32768.))) : bars[i];
        fill(dc, {px(x),px(46-amplitude),px(x+5),px(46+amplitude)}, mint);
    }
    EndPaint(mainWindow, &ps);
}
void refreshDevices() {
    SendMessage(paired, CB_RESETCONTENT, 0, 0);
    BLUETOOTH_DEVICE_SEARCH_PARAMS params{};
    params.dwSize = sizeof(params);
    params.fReturnAuthenticated = TRUE;
    BLUETOOTH_DEVICE_INFO info{};
    info.dwSize = sizeof(info);
    auto find = BluetoothFindFirstDevice(&params, &info);
    if (find) {
        do {
            wchar_t label[300];
            swprintf(label, 300, L"%ls   ·   %02X:%02X", info.szName,
                     info.Address.rgBytes[1], info.Address.rgBytes[0]);
            auto index = SendMessage(paired, CB_ADDSTRING, 0, (LPARAM)label);
            SendMessage(paired, CB_SETITEMDATA, index, (LPARAM)info.Address.ullLong);
        } while (BluetoothFindNextDevice(find, &info));
        BluetoothFindDeviceClose(find);
    }
    if (SendMessage(paired, CB_GETCOUNT, 0, 0) == 0)
        message(L"未找到设备，请先在 Windows 蓝牙设置中配对。");
    else {
        SendMessage(paired, CB_SETCURSEL, 0, 0);
        message(L"请在安卓端选择蓝牙直连，并选择这台电脑。");
    }
}
void switchMode(bool useBluetooth) {
    bluetooth = useBluetooth;
    for (HWND h : {ipLabel, ip, passwordLabel, password, search, request}) ShowWindow(h, bluetooth ? SW_HIDE : SW_SHOW);
    for (HWND h : {paired, btLabel, btTip, refresh}) ShowWindow(h, bluetooth ? SW_SHOW : SW_HIDE);
    if (bluetooth) refreshDevices();
    else message(L"请在平板上点「开始接收」，再搜索配对。也可填地址直接请求配对。");
    InvalidateRect(mainWindow, nullptr, TRUE);
}
AudioChoice audioChoice() {
    auto index = size_t(SendMessageW(audioOutput, CB_GETCURSEL, 0, 0));
    if (index < virtualDevices.size()) return {AudioMode::Virtual, virtualDevices[index].id};
    return {index == virtualDevices.size() ? AudioMode::Mute : AudioMode::Mirror, {}};
}
void outputChanged(bool save) {
    const auto choice = audioChoice();
    const wchar_t* hint = choice.mode == AudioMode::Virtual ?
        L"发送时自动将 Windows 输出切到所选虚拟声卡，仅耳机出声。\n停止发送、断开连接或退出时自动恢复原输出。" : choice.mode == AudioMode::Mute ?
        L"发送时尝试静音电脑扬声器，停止后恢复原静音状态。\n部分声卡会同时静音回环音频，耳机无声时可改用虚拟声卡。" :
        L"采集当前默认播放设备的声音，电脑也会出声。\n点「虚拟声卡」可配置仅耳机出声。";
    SetWindowTextW(audioHint, hint);
    if (!save) return;
    try {
        if (!choice.targetId.empty()) AudioSettings{}.write(L"AudioEndpointId", choice.targetId);
        DWORD mode = DWORD(choice.mode);
        checkAudio(HRESULT_FROM_WIN32(RegSetKeyValueW(HKEY_CURRENT_USER, preferences, L"AudioMode",
            REG_DWORD, &mode, sizeof(mode))), L"无法保存音频输出偏好");
    } catch (const wstring& error) { message(error); }
}
void refreshOutputs() {
    SendMessageW(audioOutput, CB_RESETCONTENT, 0, 0);
    virtualDevices.clear();
    wstring lastId;
    try {
        virtualDevices = virtualOutputs();
        lastId = AudioSettings{}.read(L"AudioEndpointId");
    } catch (const wstring& error) { message(error); }
    DWORD mode = DWORD(AudioMode::Mirror), bytes = sizeof(mode);
    RegGetValueW(HKEY_CURRENT_USER, preferences, L"AudioMode", RRF_RT_REG_DWORD, nullptr, &mode, &bytes);
    int selected = virtualDevices.empty() && mode != DWORD(AudioMode::Mute) ? 1 : 0;
    for (const auto& device : virtualDevices) {
        auto label = L"接管虚拟声卡 · " + device.name + headphonesOnly;
        auto item = SendMessageW(audioOutput, CB_ADDSTRING, 0, (LPARAM)label.c_str());
        if (device.id == lastId) selected = int(item);
    }
    SendMessageW(audioOutput, CB_ADDSTRING, 0, (LPARAM)L"默认输出 · 尝试静音电脑（免驱折中）");
    SendMessageW(audioOutput, CB_ADDSTRING, 0, (LPARAM)L"默认输出 · 电脑与耳机同时出声");
    SendMessageW(audioOutput, CB_SETCURSEL, selected, 0);
    outputChanged(false);
}
void showAudioGuide() {
    const TASKDIALOG_BUTTON buttons[] = {
        {101, L"VB-CABLE\n打开 VB-Audio 官方下载页"},
        {102, L"Virtual Audio Driver\n打开开源项目的签名驱动发布页"},
    };
    TASKDIALOGCONFIG dialog{};
    dialog.cbSize = sizeof(dialog);
    dialog.hwndParent = mainWindow;
    dialog.dwFlags = TDF_ALLOW_DIALOG_CANCELLATION | TDF_USE_COMMAND_LINKS;
    dialog.dwCommonButtons = TDCBF_CLOSE_BUTTON;
    dialog.pszWindowTitle = L"虚拟声卡 · 声桥 PadEar";
    dialog.pszMainInstruction = virtualDevices.empty() ?
        L"未检测到可用的虚拟声卡" : L"已检测到虚拟声卡，可在「电脑音频输出」中选择";
    dialog.pszContent = L"安装一种驱动后，按提示重启，再点「刷新」。发送时声桥会自动切换输出，停止后恢复。\n\n"
        L"Steam 用户也可选择 Steam Streaming Speakers。若已有虚拟声卡未被识别，可在 Windows 声音设置中把它改名为「声桥 PadEar」。";
    dialog.cButtons = ARRAYSIZE(buttons);
    dialog.pButtons = buttons;
    dialog.nDefaultButton = IDCLOSE;
    int clicked = 0;
    if (FAILED(TaskDialogIndirect(&dialog, &clicked, nullptr, nullptr))) {
        MessageBoxW(mainWindow, dialog.pszContent, dialog.pszMainInstruction, MB_OK | MB_ICONINFORMATION);
        return;
    }
    if (clicked != 101 && clicked != 102) return;
    auto url = clicked == 101 ? L"https://vb-audio.com/Cable/" :
        L"https://github.com/VirtualDrivers/Virtual-Audio-Driver/releases";
    if (INT_PTR(ShellExecuteW(mainWindow, L"open", url, nullptr, nullptr, SW_SHOWNORMAL)) <= 32)
        MessageBoxW(mainWindow, url, L"无法打开浏览器，请访问以下网址", MB_OK | MB_ICONINFORMATION);
}
void update() {
    for (HWND h : {ip, password, lan, bt, paired, refresh, search, request, audioOutput, audioRefresh, idleBox}) EnableWindow(h, !running);
    EnableWindow(test, streaming && !cancel);
    EnableWindow(go, !running || !cancel);
    SetWindowTextW(go, !running ? L"开始发送" : cancel ? L"正在停止…" : pairing ? L"取消" : L"停止发送");
    updateTray();
    InvalidateRect(mainWindow, nullptr, TRUE);
}
void requestExit() {
    if (!running) {
        DestroyWindow(mainWindow);
        return;
    }
    closing = true;
    cancel = true;
    update();
    message(L"正在关闭连接…");
}
void transfer(wstring address, std::string code, BTH_ADDR device, AudioChoice choice,
              bool autoWatch, bool idleRelease, bool pairFirst) {
    wstring result;
    bool restoreFailed = false;
    HRESULT com = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    try {
        checkAudio(com, L"初始化音频服务失败");
        auto savePair = [](const wstring& ipAddress, const std::string& secret) {
            // Synchronous so the UI saves the actual credential before the LAN probe.
            SendMessageW(mainWindow, PAIRED, (WPARAM)&ipAddress, (LPARAM)&secret);
        };
        if (pairFirst) {
            code = PairExchange().request(address, cancel, [](const wstring& digits) {
                SendMessageW(mainWindow, SHOW_SAS, 0, (LPARAM)digits.c_str());
            });
            if (!cancel) savePair(address, code);
        }
        while (!cancel) {
            const auto started = Clock::now();
            if (autoWatch) PostMessageW(mainWindow, WATCHING, 0, 0);
            std::unique_ptr<Sender> sender;
            bool startedStream = false;
            try {
                if (device) {
                    Socket rfcomm;
                    auto wifi = BluetoothSender::open(rfcomm, device, cancel, [&](const wstring& offered, const std::string& key) {
                        address = offered;
                        code = key;
                        if (!cancel) savePair(address, code);
                    });
                    if (wifi) {
                        device = 0; // Subsequent reconnects use the verified LAN credentials.
                        sender = std::move(wifi);
                        PostMessageW(mainWindow, UPGRADED, 0, 0);
                    } else if (!cancel) sender = std::make_unique<BluetoothSender>(rfcomm);
                } else {
                    auto link = std::make_unique<LanSender>();
                    const auto previous = address;
                    address = link->open(address, code, cancel, autoWatch);
                    sender = std::move(link);
                    if (!cancel && (!pairFirst || previous != address)) savePair(address, code);
                    pairFirst = false;
                }

                // Keep routeIdle signalled while probing. Only a verified peer may change audio.
                ResetEvent(routeIdle);
                if (!cancel) {
                    WindowsAudio audio;
                    AudioTakeoverGuard guard(audio, restoreFailed);
                    Loopback source(guard.activate(choice));
                    if (!cancel) {
                        startedStream = true;
                        testTone = false;
                        PostMessageW(mainWindow, READY, WPARAM(choice.mode), 0);
                        source.stream(*sender, cancel, testTone, peak, idleRelease, [](bool idle) {
                            PostMessageW(mainWindow, IDLE_STATE, idle, 0);
                        });
                    }
                }
            } catch (const wstring& error) {
                result = error;
            }
            SetEvent(routeIdle);
            if (sender) sender->finish();
            // Never repeat a failed audio takeover or override a manual stop.
            if (cancel || device || !autoConnect || restoreFailed ||
                (!startedStream && (sender || !autoWatch))) break;
            sender.reset();
            autoWatch = true;
            if (startedStream) continue;
            while (!cancel && autoConnect && Clock::now() - started < 3500ms) Sleep(100);
            if (!autoConnect) break;
        }
    } catch (const wstring& error) {
        result = error;
    } catch (...) {
        result = L"发送失败，请检查音频设备与连接。";
    }
    SetEvent(routeIdle);
    if (SUCCEEDED(com)) CoUninitialize();
    if (restoreFailed) result = L"未能完全恢复电脑输出。请检查 Windows 声音设置，接回原设备后重启声桥重试。";
    else if (cancel && pairFirst) result = L"已取消配对。平板若仍显示请求，可点「拒绝」关闭。";
    else if (cancel || result.empty()) result = L"已停止发送。安卓端仍在等待时，可直接再次发送。";
    PostMessageW(mainWindow, DONE, 0, (LPARAM)new wstring(result));
}
void searchLan() {
    cancel = false;
    running = pairing = true;
    update();
    message(L"正在搜索等待配对的平板…");
    worker = std::thread([] {
        try {
            auto found = searchTablets(cancel);
            PostMessageW(mainWindow, TABLETS, 0, (LPARAM)new std::vector<Tablet>(std::move(found)));
        } catch (const wstring& error) {
            PostMessageW(mainWindow, DONE, 0, (LPARAM)new wstring(error));
        }
    });
}

void toggle(bool automatic = false, bool pairFirst = false) {
    if (running) {
        cancel = true;
        update();
        return;
    }
    BTH_ADDR device = 0;
    wstring address = entry(ip);
    std::string code;
    if (bluetooth) {
        auto index = SendMessage(paired, CB_GETCURSEL, 0, 0);
        if (index == CB_ERR) { restoreWindow(); message(L"请先选择蓝牙接收设备。"); return; }
        device = SendMessage(paired, CB_GETITEMDATA, index, 0);
    } else {
        IN_ADDR parsed{};
        if (!address.empty() && InetPtonW(AF_INET, address.c_str(), &parsed) != 1) {
            if (automatic) address.clear();
            else {
                restoreWindow();
                message(L"请填写安卓端显示的 IPv4 地址，或留空自动发现。");
                SetFocus(ip);
                return;
            }
        }
        auto typed = entry(password);
        code.assign(typed.begin(), typed.end());
        if (!automatic && typed.empty()) pairFirst = true;
        if (pairFirst && address.empty()) return searchLan();
        if (!pairFirst && (!validCode(code) || wstring(code.begin(), code.end()) != typed)) {
            if (automatic) return;
            restoreWindow();
            message(L"请输入安卓端显示的 12 位配对码，可以包含空格。");
            SetFocus(password);
            return;
        }
        // Starting again with an already verified pairing also works while the tablet is offline.
        if (!pairFirst && !automatic && autoConnect && checked(rememberBox) && code == loadCode(preferences))
            automatic = true;
    }
    peak = 0;
    cancel = false;
    testTone = false;
    running = true;
    upgraded = false;
    pairing = pairFirst;
    watching = automatic;
    update();
    message(pairFirst ? L"正在请求配对，请在平板上核对数字…" : L"正在连接接收设备…");
    worker = std::thread(transfer, address, code, device, audioChoice(), automatic, checked(idleBox), pairFirst);
}
void sendingStatus() {
    if (bluetooth || upgraded) {
        wstring mode = upgraded ? L"已通过蓝牙完成配对，自动切换至局域网低延迟模式" :
                                  L"局域网不可达，已自动降级为蓝牙直连 Opus 128 kbps";
        message(mode + (sleeping ? L"\n已连接 · 电脑静音中（已释放耳机）" :
            audioChoice().mode == AudioMode::Mute ? L"\n正在发送 · 已尝试静音电脑" : L"\n正在发送"));
    } else if (sleeping) {
        message(L"已连接 · 电脑静音中（已释放耳机）");
    } else if (audioChoice().mode == AudioMode::Mute) {
        message(L"正在发送 · 已尝试静音电脑。若耳机无声，建议改用虚拟声卡。");
    } else {
        wstring transport = L"局域网 PCM 16 位 · 加密传输";
        message(L"正在发送 · " + transport +
            (audioChoice().mode == AudioMode::Virtual ? L" · 已接管虚拟声卡" : L" · 电脑同时出声"));
    }
}
void createControls() {
    regular = font(15, FW_NORMAL);
    bold = font(16, FW_SEMIBOLD);
    heading = font(26, FW_BOLD);
    large = font(20, FW_NORMAL);
    lan = button(LAN, L"局域网  ·  低延迟", 28, 110, 278, 42);
    bt = button(BT, L"蓝牙直连", 314, 110, 278, 42);
    ipLabel = control(L"STATIC", L"平板地址（可留空搜索）", SS_LEFT, 30, 164, 410, 23);
    ip = control(L"EDIT", L"", WS_TABSTOP | ES_AUTOHSCROLL, 29, 190, 320, 35, 106, large, WS_EX_CLIENTEDGE);
    search = button(SEARCH, L"搜索配对", 358, 189, 112, 37);
    request = button(REQUEST, L"请求配对", 478, 189, 113, 37);
    wchar_t lastIp[INET_ADDRSTRLEN]{};
    DWORD bytes = sizeof(lastIp);
    if (RegGetValueW(HKEY_CURRENT_USER, preferences, L"LastIp", RRF_RT_REG_SZ,
                     nullptr, lastIp, &bytes) == ERROR_SUCCESS)
        SetWindowTextW(ip, lastIp);
    passwordLabel = control(L"STATIC", L"手动配对码（备用）", SS_LEFT, 30, 234, 365, 23);
    password = control(L"EDIT", L"", WS_TABSTOP | ES_AUTOHSCROLL | ES_UPPERCASE,
                       29, 260, 562, 35, 107, large, WS_EX_CLIENTEDGE);
    rememberBox = control(L"BUTTON", L"记住配对码", BS_AUTOCHECKBOX | WS_TABSTOP,
                          466, 159, 125, 29, REMEMBER);
    setChecked(rememberBox, readFlag(L"RememberCode"));
    if (checked(rememberBox)) {
        auto code = loadCode(preferences);
        SetWindowTextW(password, wstring(code.begin(), code.end()).c_str());
        if (!code.empty()) SetWindowTextW(passwordLabel, L"已配对 · 已保存配对码");
    }
    for (HWND input : {ip, password}) {
        SendMessage(input, EM_SETMARGINS, EC_LEFTMARGIN | EC_RIGHTMARGIN, MAKELPARAM(px(8),px(8)));
        SendMessage(input, EM_SETLIMITTEXT, 40, 0);
    }
    btLabel = control(L"STATIC", L"已配对的安卓设备", SS_LEFT, 30, 164, 410, 23);
    paired = control(L"COMBOBOX", L"", CBS_DROPDOWNLIST | WS_VSCROLL | WS_TABSTOP,
                     29, 193, 470, 200, 108, bold);
    refresh = button(REFRESH, L"刷新", 505, 187, 87, 38);
    btTip = control(L"STATIC", L"请先在系统设置中完成蓝牙配对。声桥会通过蓝牙交换局域网连接信息，\n优先切至低延迟局域网，网络不通时自动降级为蓝牙直连 Opus。",
                    SS_LEFT, 30, 241, 561, 56);
    control(L"STATIC", L"电脑音频输出", SS_LEFT, 30, 309, 560, 23);
    audioOutput = control(L"COMBOBOX", L"", CBS_DROPDOWNLIST | CBS_OWNERDRAWFIXED | CBS_HASSTRINGS |
                          WS_VSCROLL | WS_TABSTOP, 29, 338, 404, 230, AUDIO_OUTPUT);
    SendMessageW(audioOutput, CB_SETDROPPEDWIDTH, px(620), 0);
    audioRefresh = button(AUDIO_REFRESH, L"刷新", 441, 336, 55, 36);
    button(AUDIO_GUIDE, L"虚拟声卡", 504, 336, 88, 36);
    go = button(GO, L"开始发送", 28, 393, 375, 50);
    test = button(TEST, L"发送测试音", 413, 393, 179, 50);
    status = control(L"STATIC", L"", SS_LEFT, 30, 458, 561, 50);
    startupBox = control(L"BUTTON", L"开机自启（后台运行）", BS_AUTOCHECKBOX | WS_TABSTOP,
                         30, 510, 270, 32, AUTOSTART);
    closeBox = control(L"BUTTON", L"关闭时最小化到托盘", BS_AUTOCHECKBOX | WS_TABSTOP,
                       320, 510, 270, 32, CLOSE_TO_TRAY);
    autoBox = control(L"BUTTON", L"启动时自动连接（断开后自动重连）", BS_AUTOCHECKBOX | WS_TABSTOP,
                      30, 542, 288, 32, AUTO_CONNECT);
    idleBox = control(L"BUTTON", L"电脑无声时释放耳机通道", BS_AUTOCHECKBOX | WS_TABSTOP,
                      320, 542, 270, 32, IDLE_RELEASE);
    syncStartup();
    setChecked(closeBox, readFlag(L"CloseToTray"));
    autoConnect = readFlag(L"AutoConnect");
    setChecked(autoBox, autoConnect);
    setChecked(idleBox, readFlag(L"IdleRelease"));
    audioHint = control(L"STATIC", L"", SS_LEFT, 30, 584, 561, 54);
    switchMode(false);
    refreshOutputs();
    update();
}
LRESULT CALLBACK windowProc(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp) {
    if (taskbarCreated && msg == taskbarCreated) { updateTray(); return 0; }
    if (showWindowMessage && msg == showWindowMessage) { restoreWindow(); return 0; }
    switch (msg) {
    case WM_CREATE:
        mainWindow = hwnd;
        tray.cbSize = sizeof(tray);
        tray.hWnd = hwnd;
        tray.uID = 1;
        tray.uFlags = NIF_MESSAGE | NIF_ICON | NIF_TIP;
        tray.uCallbackMessage = TRAY;
        tray.hIcon = LoadIconW(GetModuleHandleW(nullptr), MAKEINTRESOURCEW(1));
        createControls();
        return 0;
    case TRAY:
        if (lp == WM_LBUTTONUP || lp == WM_LBUTTONDBLCLK || lp == NIN_SELECT || lp == NIN_KEYSELECT)
            restoreWindow();
        else if (lp == WM_RBUTTONUP || lp == WM_CONTEXTMENU) trayMenu();
        return 0;
    case WM_SIZE:
        if (wp == SIZE_MINIMIZED) ShowWindow(hwnd, SW_HIDE);
        return 0;
    case WM_PAINT: paint(); return 0;
    case WM_MEASUREITEM:
        if (wp == AUDIO_OUTPUT) {
            reinterpret_cast<MEASUREITEMSTRUCT*>(lp)->itemHeight = px(25);
            return TRUE;
        }
        break;
    case WM_DRAWITEM:
        if (wp == AUDIO_OUTPUT) drawOutput(*reinterpret_cast<DRAWITEMSTRUCT*>(lp));
        else drawButton(*reinterpret_cast<DRAWITEMSTRUCT*>(lp));
        return TRUE;
    case WM_CTLCOLOREDIT:
        SetTextColor((HDC)wp, navy);
        SetBkColor((HDC)wp, white);
        return (LRESULT)field;
    case WM_CTLCOLORBTN:
    case WM_CTLCOLORSTATIC:
        SetBkColor((HDC)wp, paper);
        SetTextColor((HDC)wp, (HWND)lp == status ? green : muted);
        return (LRESULT)background;
    case WM_COMMAND:
        switch (LOWORD(wp)) {
        case LAN: if (!running) switchMode(false); break;
        case BT: if (!running) switchMode(true); break;
        case SEARCH: if (!running && !bluetooth) searchLan(); break;
        case REQUEST: if (!running && !bluetooth) toggle(false, true); break;
        case 107:
            if (passwordLabel && !running && HIWORD(wp) == EN_CHANGE)
                SetWindowTextW(passwordLabel, L"手动配对码（备用）");
            break;
        case REFRESH: if (!running) refreshDevices(); break;
        case AUDIO_OUTPUT:
            if (!running && HIWORD(wp) == CBN_SELCHANGE) outputChanged(true);
            break;
        case AUDIO_REFRESH: if (!running) refreshOutputs(); break;
        case AUDIO_GUIDE: showAudioGuide(); break;
        case OPEN: restoreWindow(); break;
        case GO: if (IsWindowEnabled(go)) toggle(); break;
        case AUTOSTART: setStartup(lp ? checked(startupBox) : !checked(startupBox)); break;
        case CLOSE_TO_TRAY: saveFlag(L"CloseToTray", closeBox); break;
        case IDLE_RELEASE: saveFlag(L"IdleRelease", idleBox); break;
        case REMEMBER:
            if (!checked(rememberBox) && !saveCode(preferences, {})) {
                setChecked(rememberBox, true);
                message(L"清除配对失败，请检查系统权限。");
            } else if (saveFlag(L"RememberCode", rememberBox) && !checked(rememberBox)) {
                SetWindowTextW(passwordLabel, L"手动配对码（备用）");
                if (!running) message(L"已清除保存的配对码。");
            }
            break;
        case AUTO_CONNECT:
            if (!lp) setChecked(autoBox, !checked(autoBox));
            if (!saveFlag(L"AutoConnect", autoBox)) break;
            autoConnect = checked(autoBox);
            if (!autoConnect && watching && !cancel) toggle();
            else if (autoConnect && !running && !bluetooth) toggle(true);
            break;
        case QUIT: requestExit(); break;
        case TEST: if (streaming) testTone = true; break;
        }
        return 0;
    case WATCHING:
        if (!cancel && (!watching || streaming)) {
            watching = true;
            streaming = sleeping = false;
            KillTimer(hwnd, 1);
            update();
        }
        if (!cancel) message(L"等待接收端上线 · 正在自动发现。点「停止发送」可取消并重新配对。");
        return 0;
    case TABLETS: {
        std::unique_ptr<std::vector<Tablet>> found((std::vector<Tablet>*)lp);
        worker.join();
        running = pairing = false;
        update();
        if (closing) { DestroyWindow(hwnd); return 0; }
        if (cancel || !IsWindowVisible(hwnd)) { message(L"已取消搜索。"); return 0; }
        if (found->empty()) {
            message(L"未搜到平板，请检查平板是否已开始接收，或填写平板地址后点「请求配对」。");
            return 0;
        }
        HMENU menu = CreatePopupMenu();
        if (!menu) return 0;
        for (size_t i = 0; i < found->size(); ++i) {
            auto name = found->at(i).name;
            std::replace(name.begin(), name.end(), L'&', L'＆');
            auto label = name + L"  ·  " + found->at(i).address;
            AppendMenuW(menu, MF_STRING, i + 1, label.c_str());
        }
        RECT r;
        GetWindowRect(ip, &r);
        message(L"选择平板即可请求配对。");
        UINT choice = TrackPopupMenuEx(menu, TPM_RETURNCMD | TPM_NONOTIFY, r.left, r.bottom, hwnd, nullptr);
        DestroyMenu(menu);
        if (choice && choice <= found->size() && !running && !closing && !bluetooth) {
            SetWindowTextW(ip, found->at(choice - 1).address.c_str());
            toggle(false, true);
        }
        return 0;
    }
    case SHOW_SAS:
        if (!cancel) {
            SendMessageW(status, WM_SETFONT, (WPARAM)large, TRUE);
            message(wstring(L"核对码  ") + (PCWSTR)lp + L"   ·   两端数字一致时，请在平板确认配对");
        }
        return 0;
    case PAIRED: {
        if (cancel) return 0;
        SendMessageW(status, WM_SETFONT, (WPARAM)regular, TRUE);
        const auto& address = *reinterpret_cast<const wstring*>(wp);
        const auto& code = *reinterpret_cast<const std::string*>(lp);
        SetWindowTextW(ip, address.c_str());
        SetWindowTextW(password, wstring(code.begin(), code.end()).c_str());
        if (!bluetooth || checked(rememberBox))
            RegSetKeyValueW(HKEY_CURRENT_USER, preferences, L"LastIp", REG_SZ, address.c_str(),
                            DWORD((address.size() + 1) * sizeof(wchar_t)));
        bool saved = checked(rememberBox) && saveCode(preferences, code);
        SetWindowTextW(passwordLabel, saved ? L"已配对 · 已保存配对码" : L"已配对 · 仅本次使用");
        if (checked(rememberBox) && !saved) {
            setChecked(rememberBox, false);
            message(L"无法加密保存配对码，本次仍可连接。");
        } else if (pairing) message(L"配对成功，正在连接…");
        return 0;
    }
    case UPGRADED:
        upgraded = true;
        switchMode(false);
        message(L"已通过蓝牙完成配对，自动切换至局域网低延迟模式。");
        return 0;
    case READY:
        if (!cancel) {
            pairing = watching = sleeping = false;
            streaming = true;
            update();
            if (AudioMode(wp) == AudioMode::Virtual) outputChanged(true);
            sendingStatus();
            SetTimer(hwnd, 1, 80, nullptr);
        }
        return 0;
    case IDLE_STATE:
        if (streaming && !cancel) {
            sleeping = wp != 0;
            sendingStatus();
            updateTray();
        }
        return 0;
    case WM_TIMER: {
        if (wp == 2) { updateTray(); return 0; }
        RECT meter{px(clientWidth - 90), 0, px(clientWidth - 28), px(92)};
        InvalidateRect(hwnd, &meter, FALSE);
        return 0;
    }
    case DONE: {
        std::unique_ptr<wstring> result((wstring*)lp);
        worker.join();
        KillTimer(hwnd, 1);
        running = streaming = watching = sleeping = pairing = false;
        SendMessageW(status, WM_SETFONT, (WPARAM)regular, TRUE);
        update();
        message(*result);
        if (closing) DestroyWindow(hwnd);
        return 0;
    }
    case WM_CLOSE:
        if (!closing && checked(closeBox)) ShowWindow(hwnd, SW_HIDE);
        else requestExit();
        return 0;
    case WM_QUERYENDSESSION: return TRUE;
    case WM_ENDSESSION:
        if (wp) {
            requestExit();
            // Windows may terminate us immediately after WM_ENDSESSION returns.
            if (running) WaitForSingleObject(routeIdle, 1200);
        }
        return 0;
    case WM_DESTROY:
        Shell_NotifyIconW(NIM_DELETE, &tray);
        PostQuitMessage(0);
        return 0;
    }
    return DefWindowProcW(hwnd, msg, wp, lp);
}
bool samePath(PCWSTR left, PCWSTR right) {
    return CompareStringOrdinal(left, -1, right, -1, TRUE) == CSTR_EQUAL;
}

bool startupPointsTo(const wstring& previous) {
    wstring command(32768, L'\0');
    DWORD bytes = DWORD(command.size() * sizeof(wchar_t));
    if (RegGetValueW(HKEY_CURRENT_USER, runKey, L"PadEar", RRF_RT_REG_SZ, nullptr,
                     command.data(), &bytes) != ERROR_SUCCESS || command.front() == 0) return false;
    int argc = 0;
    auto args = CommandLineToArgvW(command.c_str(), &argc);
    bool matches = args && argc && samePath(args[0], previous.c_str());
    if (args) LocalFree(args);
    return matches;
}

bool takeInstance(HANDLE& instance, bool minimized, bool& migrateStartup) {
    constexpr auto mutexName = L"Local\\PadEarSenderSingleInstance";
    instance = CreateMutexW(nullptr, FALSE, mutexName);
    if (instance && GetLastError() != ERROR_ALREADY_EXISTS) return true;
    HWND previous = nullptr;
    for (int i = 0; instance && i < 20; ++i) {
        previous = FindWindowW(L"PadEar", nullptr);
        if (previous) break;
        Sleep(50);
    }
    DWORD pid = 0;
    if (previous) GetWindowThreadProcessId(previous, &pid);
    HANDLE process = pid ? OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION | SYNCHRONIZE, FALSE, pid) : nullptr;
    const auto oldPath = process ? executablePath(process) : wstring{};
    const auto path = executablePath();
    bool same = !oldPath.empty() && samePath(oldPath.c_str(), path.c_str());
    bool exited = false;
    if (same) {
        AllowSetForegroundWindow(pid);
        if (showWindowMessage) PostMessageW(previous, showWindowMessage, 0, 0);
    } else if (!minimized && !oldPath.empty() && !path.empty()) {
        migrateStartup = startupPointsTo(oldPath);
        // QUIT is the tray command used since v1.0. It restores the audio route before exit.
        exited = PostMessageW(previous, WM_COMMAND, QUIT, 0) &&
                 WaitForSingleObject(process, 4000) == WAIT_OBJECT_0;
    }
    if (process) CloseHandle(process);
    if (instance) CloseHandle(instance);
    if (exited) {
        // Our duplicate handle also kept the old mutex alive. Reacquire before initializing.
        instance = CreateMutexW(nullptr, FALSE, mutexName);
        if (instance && GetLastError() != ERROR_ALREADY_EXISTS) return true;
        if (instance) CloseHandle(instance);
    }
    if (!same && !minimized)
        MessageBoxW(nullptr, L"无法自动退出旧版声桥。请在右下角系统托盘右键单击旧版声桥图标，选择「退出」，再打开新版。",
                    windowTitle, MB_OK | MB_ICONWARNING);
    return false;
}
} // namespace

int WINAPI wWinMain(HINSTANCE module, HINSTANCE, PWSTR, int show) {
    bool minimized = false;
    int argc = 0;
    auto args = CommandLineToArgvW(GetCommandLineW(), &argc);
    if (args) {
        for (int i = 1; i < argc; ++i)
            if (!wcscmp(args[i], L"--minimized")) minimized = true;
        LocalFree(args);
    }
    HANDLE instance = nullptr;
    bool migrateStartup = false;
    if (!takeInstance(instance, minimized, migrateStartup)) return 0;
    INITCOMMONCONTROLSEX controls{sizeof(controls), ICC_STANDARD_CLASSES | ICC_WIN95_CLASSES};
    if (!InitCommonControlsEx(&controls)) InitCommonControls();
    if (!IsProcessDPIAware()) SetProcessDPIAware();
    auto screen = GetDC(nullptr);
    dpi = GetDeviceCaps(screen, LOGPIXELSX);
    ReleaseDC(nullptr, screen);
    WSADATA data;
    if (WSAStartup(MAKEWORD(2, 2), &data)) return 1;
    routeIdle = CreateEventW(nullptr, TRUE, TRUE, nullptr);
    if (!routeIdle) return 1;
    HRESULT com = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
    bool restored = false;
    try {
        WindowsAudio audio;
        restored = restorePending(audio);
    } catch (const wstring&) { /* The audio service may still be starting at login. */ }
    background = CreateSolidBrush(paper);
    field = CreateSolidBrush(white);
    WNDCLASSW wc{};
    wc.lpszClassName = L"PadEar";
    wc.hCursor = LoadCursor(nullptr, IDC_ARROW);
    wc.hIcon = LoadIcon(module, MAKEINTRESOURCE(1));
    wc.lpfnWndProc = windowProc;
    wc.hInstance = module;
    wc.hbrBackground = background;
    RegisterClassW(&wc);
    DWORD style = WS_OVERLAPPED | WS_CAPTION | WS_SYSMENU | WS_MINIMIZEBOX | WS_CLIPCHILDREN;
    RECT rect{0,0,px(clientWidth),px(648)};
    AdjustWindowRect(&rect, style, FALSE);
    HWND window = CreateWindowW(wc.lpszClassName, windowTitle, style, CW_USEDEFAULT, CW_USEDEFAULT,
        rect.right - rect.left, rect.bottom - rect.top, nullptr, nullptr, module, nullptr);
    if (!window) return 1;
    if (migrateStartup) setStartup(true);
    if (!restored) message(L"无法检查或恢复上次的音频输出，请确认原设备已连接后重启声桥。");
    if (!minimized) {
        ShowWindow(window, show);
        SetFocus(ip);
    }
    if (autoConnect && checked(rememberBox)) toggle(true);
    MSG msg{};
    while (GetMessageW(&msg, nullptr, 0, 0) > 0) {
        if (msg.message == WM_KEYDOWN && msg.wParam == VK_RETURN &&
            (msg.hwnd == password || msg.hwnd == ip)) { toggle(); continue; }
        if (!IsDialogMessageW(window, &msg)) { TranslateMessage(&msg); DispatchMessageW(&msg); }
    }
    for (auto f : {regular, bold, heading, large}) DeleteObject(f);
    DeleteObject(background);
    DeleteObject(field);
    if (SUCCEEDED(com)) CoUninitialize();
    CloseHandle(routeIdle);
    WSACleanup();
    CloseHandle(instance);
    return 0;
}
