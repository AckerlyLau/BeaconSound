#include "capture.hpp"
#include <commctrl.h>
#include <shellapi.h>
#include <thread>

namespace {
constexpr UINT READY = WM_APP + 1, DONE = WM_APP + 2, TRAY = WM_APP + 3;
const UINT taskbarCreated = RegisterWindowMessageW(L"TaskbarCreated");
const UINT showWindowMessage = RegisterWindowMessageW(L"PadEarShowWindow");
constexpr int LAN = 101, BT = 102, GO = 103, TEST = 104, REFRESH = 105;
constexpr int AUTOSTART = 109, CLOSE_TO_TRAY = 110, OPEN = 111, QUIT = 112;
constexpr wchar_t preferences[] = L"Software\\PadEar";
constexpr wchar_t runKey[] = L"Software\\Microsoft\\Windows\\CurrentVersion\\Run";
constexpr COLORREF navy = RGB(17,45,52), green = RGB(0,103,85), mint = RGB(134,242,201),
    paper = RGB(244,247,246), white = RGB(255,255,255), muted = RGB(76,98,102);
HWND mainWindow, ip, password, ipLabel, passwordLabel, paired, btLabel, btTip, refresh,
     go, test, lan, bt, status, startupBox, closeBox;
NOTIFYICONDATAW tray{};
bool trayAdded = false;
HFONT regular, bold, heading, large;
HBRUSH background, field;
bool bluetooth = false, running = false, streaming = false, closing = false;
std::atomic_bool cancel(false), testTone(false);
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
wstring startupCommand() {
    wstring path(32768, L'\0');
    DWORD length = GetModuleFileNameW(nullptr, path.data(), DWORD(path.size()));
    if (!length || length >= path.size()) return {};
    path.resize(length);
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
    const wchar_t* info = L"Windows 音频发送端   /   48 kHz 立体声";
    TextOutW(dc, px(30), px(55), info, lstrlenW(info));
    const int bars[] = {5, 13, 22, 10, 6};
    for (int i = 0; i < 5; i++) {
        int x = 395 + i * 12;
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
    for (HWND h : {ipLabel, ip, passwordLabel, password}) ShowWindow(h, bluetooth ? SW_HIDE : SW_SHOW);
    for (HWND h : {paired, btLabel, btTip, refresh}) ShowWindow(h, bluetooth ? SW_SHOW : SW_HIDE);
    if (bluetooth) refreshDevices();
    else message(L"请在安卓端点「开始接收」，然后填入地址和连接码。");
    InvalidateRect(mainWindow, nullptr, TRUE);
}
void update() {
    for (HWND h : {ip, password, lan, bt, paired, refresh}) EnableWindow(h, !running);
    EnableWindow(test, streaming && !cancel);
    EnableWindow(go, !running || !cancel);
    SetWindowTextW(go, !running ? L"开始发送" : cancel ? L"正在停止…" : L"停止发送");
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
void transfer(wstring address, std::string code, BTH_ADDR device) {
    wstring result;
    std::unique_ptr<Sender> sender;
    HRESULT com = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    try {
        checkAudio(com, L"初始化音频服务失败");
        Loopback source;
        if (device) {
            auto link = std::make_unique<BluetoothSender>();
            link->open(device, cancel);
            sender = std::move(link);
        } else {
            auto link = std::make_unique<LanSender>();
            link->open(address, code, cancel);
            sender = std::move(link);
            RegSetKeyValueW(HKEY_CURRENT_USER, preferences, L"LastIp", REG_SZ, address.c_str(),
                            DWORD((address.size() + 1) * sizeof(wchar_t)));
        }
        if (!cancel) {
            PostMessageW(mainWindow, READY, 0, 0);
            source.stream(*sender, cancel, testTone, peak);
        }
    } catch (const wstring& msg) {
        result = msg;
    } catch (...) {
        result = L"发送失败，请检查音频设备与连接。";
    }
    if (sender) sender->finish();
    if (SUCCEEDED(com)) CoUninitialize();
    if (cancel || result.empty()) result = L"已停止发送。安卓端仍在等待时，可直接再次发送。";
    PostMessageW(mainWindow, DONE, 0, (LPARAM)new wstring(result));
}
void toggle() {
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
        if (InetPtonW(AF_INET, address.c_str(), &parsed) != 1) {
            restoreWindow();
            message(L"请填写安卓端显示的 IPv4 地址。");
            SetFocus(ip);
            return;
        }
        auto typed = entry(password);
        if (typed.size() != 12 || typed.find_first_not_of(L"ABCDEFGHJKLMNPQRSTUVWXYZ23456789") != wstring::npos) {
            restoreWindow();
            message(L"请输入安卓端显示的 12 位连接码，可以包含空格。");
            SetFocus(password);
            return;
        }
        code.assign(typed.begin(), typed.end());
    }
    peak = 0;
    cancel = false;
    testTone = false;
    running = true;
    update();
    message(L"正在连接接收设备…");
    worker = std::thread(transfer, address, code, device);
}
void createControls() {
    regular = font(15, FW_NORMAL);
    bold = font(16, FW_SEMIBOLD);
    heading = font(26, FW_BOLD);
    large = font(20, FW_NORMAL);
    lan = button(LAN, L"局域网  ·  低延迟", 28, 116, 209, 42);
    bt = button(BT, L"蓝牙直连", 243, 116, 209, 42);
    ipLabel = control(L"STATIC", L"安卓设备的本机地址", SS_LEFT, 30, 179, 420, 23);
    ip = control(L"EDIT", L"", WS_TABSTOP | ES_AUTOHSCROLL, 29, 207, 422, 35, 106, large, WS_EX_CLIENTEDGE);
    wchar_t lastIp[INET_ADDRSTRLEN]{};
    DWORD bytes = sizeof(lastIp);
    if (RegGetValueW(HKEY_CURRENT_USER, preferences, L"LastIp", RRF_RT_REG_SZ,
                     nullptr, lastIp, &bytes) == ERROR_SUCCESS)
        SetWindowTextW(ip, lastIp);
    passwordLabel = control(L"STATIC", L"本次连接码", SS_LEFT, 30, 259, 420, 23);
    password = control(L"EDIT", L"", WS_TABSTOP | ES_AUTOHSCROLL | ES_UPPERCASE,
                       29, 287, 422, 35, 107, large, WS_EX_CLIENTEDGE);
    for (HWND input : {ip, password}) {
        SendMessage(input, EM_SETMARGINS, EC_LEFTMARGIN | EC_RIGHTMARGIN, MAKELPARAM(px(8),px(8)));
        SendMessage(input, EM_SETLIMITTEXT, 40, 0);
    }
    btLabel = control(L"STATIC", L"已配对的安卓设备", SS_LEFT, 30, 179, 420, 23);
    paired = control(L"COMBOBOX", L"", CBS_DROPDOWNLIST | WS_VSCROLL | WS_TABSTOP,
                     29, 210, 330, 200, 108, bold);
    refresh = button(REFRESH, L"刷新", 365, 204, 87, 38);
    btTip = control(L"STATIC", L"请先在系统设置中完成蓝牙配对。\n蓝牙直连使用 Opus，耳机也走蓝牙时建议使用局域网。",
                    SS_LEFT, 30, 264, 421, 60);
    go = button(GO, L"开始发送", 28, 348, 283, 50);
    test = button(TEST, L"发送测试音", 321, 348, 131, 50);
    status = control(L"STATIC", L"", SS_LEFT, 30, 420, 421, 54);
    startupBox = control(L"BUTTON", L"开机自启（后台运行）", BS_AUTOCHECKBOX | WS_TABSTOP,
                         30, 476, 205, 32, AUTOSTART);
    closeBox = control(L"BUTTON", L"关闭时最小化到托盘", BS_AUTOCHECKBOX | WS_TABSTOP,
                       249, 476, 202, 32, CLOSE_TO_TRAY);
    syncStartup();
    DWORD hide = 1, size = sizeof(hide);
    if (RegGetValueW(HKEY_CURRENT_USER, preferences, L"CloseToTray", RRF_RT_REG_DWORD,
                     nullptr, &hide, &size) != ERROR_SUCCESS) hide = 1;
    setChecked(closeBox, hide != 0);
    control(L"STATIC", L"采集当前默认播放设备的系统声音，电脑也会出声。\n切换 Windows 输出设备后，请停止并重新连接。",
            SS_LEFT, 30, 527, 421, 56);
    switchMode(false);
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
    case WM_DRAWITEM: drawButton(*reinterpret_cast<DRAWITEMSTRUCT*>(lp)); return TRUE;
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
        case REFRESH: if (!running) refreshDevices(); break;
        case OPEN: restoreWindow(); break;
        case GO: if (IsWindowEnabled(go)) toggle(); break;
        case AUTOSTART: setStartup(lp ? checked(startupBox) : !checked(startupBox)); break;
        case CLOSE_TO_TRAY: {
            DWORD hide = checked(closeBox);
            if (RegSetKeyValueW(HKEY_CURRENT_USER, preferences, L"CloseToTray", REG_DWORD,
                                &hide, sizeof(hide)) != ERROR_SUCCESS) {
                setChecked(closeBox, !hide);
                message(L"无法保存关闭设置，请检查系统权限。");
            }
            break;
        }
        case QUIT: requestExit(); break;
        case TEST: if (streaming) testTone = true; break;
        }
        return 0;
    case READY:
        if (!cancel) {
            streaming = true;
            update();
            message(bluetooth ? L"正在发送  ·  蓝牙 Opus 128 kbps" : L"正在发送  ·  局域网 PCM 16 位  ·  加密传输");
            SetTimer(hwnd, 1, 80, nullptr);
        }
        return 0;
    case WM_TIMER: {
        if (wp == 2) { updateTray(); return 0; }
        RECT meter{px(390), 0, px(452), px(92)};
        InvalidateRect(hwnd, &meter, FALSE);
        return 0;
    }
    case DONE: {
        std::unique_ptr<wstring> result((wstring*)lp);
        worker.join();
        KillTimer(hwnd, 1);
        running = streaming = false;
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
        if (wp) requestExit();
        return 0;
    case WM_DESTROY:
        Shell_NotifyIconW(NIM_DELETE, &tray);
        PostQuitMessage(0);
        return 0;
    }
    return DefWindowProcW(hwnd, msg, wp, lp);
}
} // namespace

int WINAPI wWinMain(HINSTANCE module, HINSTANCE, PWSTR, int show) {
    HANDLE instance = CreateMutexW(nullptr, FALSE, L"Local\\PadEarSenderSingleInstance");
    if (!instance) return 1;
    if (GetLastError() == ERROR_ALREADY_EXISTS) {
        HWND previous = nullptr;
        for (int i = 0; i < 20 && !previous; ++i) {
            previous = FindWindowW(L"PadEar", nullptr);
            if (!previous) Sleep(50);
        }
        if (previous && showWindowMessage) {
            DWORD pid;
            GetWindowThreadProcessId(previous, &pid);
            AllowSetForegroundWindow(pid);
            PostMessageW(previous, showWindowMessage, 0, 0);
        }
        CloseHandle(instance);
        return 0;
    }
    bool minimized = false;
    int argc = 0;
    auto args = CommandLineToArgvW(GetCommandLineW(), &argc);
    if (args) {
        for (int i = 1; i < argc; ++i)
            if (!wcscmp(args[i], L"--minimized")) minimized = true;
        LocalFree(args);
    }
    INITCOMMONCONTROLSEX controls{sizeof(controls), ICC_STANDARD_CLASSES | ICC_WIN95_CLASSES};
    if (!InitCommonControlsEx(&controls)) InitCommonControls();
    if (!IsProcessDPIAware()) SetProcessDPIAware();
    auto screen = GetDC(nullptr);
    dpi = GetDeviceCaps(screen, LOGPIXELSX);
    ReleaseDC(nullptr, screen);
    WSADATA data;
    if (WSAStartup(MAKEWORD(2, 2), &data)) return 1;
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
    RECT rect{0,0,px(480),px(592)};
    AdjustWindowRect(&rect, style, FALSE);
    HWND window = CreateWindowW(wc.lpszClassName, L"声桥 PadEar", style, CW_USEDEFAULT, CW_USEDEFAULT,
        rect.right - rect.left, rect.bottom - rect.top, nullptr, nullptr, module, nullptr);
    if (!window) return 1;
    if (!minimized) {
        ShowWindow(window, show);
        SetFocus(ip);
    }
    MSG msg{};
    while (GetMessageW(&msg, nullptr, 0, 0) > 0) {
        if (msg.message == WM_KEYDOWN && msg.wParam == VK_RETURN &&
            (msg.hwnd == password || msg.hwnd == ip)) { toggle(); continue; }
        if (!IsDialogMessageW(window, &msg)) { TranslateMessage(&msg); DispatchMessageW(&msg); }
    }
    for (auto f : {regular, bold, heading, large}) DeleteObject(f);
    DeleteObject(background);
    DeleteObject(field);
    WSACleanup();
    CloseHandle(instance);
    return 0;
}
