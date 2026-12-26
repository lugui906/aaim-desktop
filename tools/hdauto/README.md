# HdAuto — 隐藏桌面自动化原型（Windows）

在**独立的隐藏桌面**里启动目标程序、截图、点击/输入、再截图做像素 diff 校验，
全程不抢用户前台焦点、不动真实鼠标键盘。

单文件 C# + Win32 P/Invoke，用系统自带的 .NET Framework 编译器编译，**不需要装 SDK**。

## 编译

```cmd
build.cmd
```

产物：`hdauto.exe`（依赖系统自带的 .NET Framework 4.x）

## 一、最小闭环（经典 Win32 程序）

```cmd
hdauto.exe demo --app C:\Windows\System32\mstsc.exe --text "192.168.1.10"
```

流程：

1. `CreateDesktopW` 建隐藏桌面
2. `CreateProcessW` + `STARTUPINFO.lpDesktop` 启动目标
3. `EnumDesktopWindows` + `PrintWindow` 逐窗口截图并拼合
4. 找到 Edit 控件，`PostMessage` 发点击 + 逐字符 `WM_CHAR`
5. 再截一张图，逐像素 diff
6. `WM_GETTEXT` 回读文本，和输入比对

判定通过需要同时满足：**像素有变化** + **文本回读一致** + **没有窗口漏到用户桌面**。

### 实测

| 目标 | 结果 |
|---|---|
| `mstsc.exe`（远程桌面连接，经典 Win32） | **PASS**：输入 `192.168.1.10` 回读一致，diff 3615 px |
| `--app self`（内置目标窗口） | **PASS**：输入 24 字符回读一致，diff 952 px |
| `notepad`（Win11 商店版） | 无法在隐藏桌面启动，自动回退到内置目标 |

截图另做 OCR 复核：对 mstsc 的截图能识别出「远程桌面连接 / 计算机(C): / 192.168.1.10」，
确认画面是真实渲染内容，不是空白图。

## 二、Store / MSIX 应用（兼容模式）

**结论：商店应用无法运行在自定义隐藏桌面上。** 实测三种方式都失败：

| 启动方式 | 结果 |
|---|---|
| `notepad.exe`（系统别名） | 进程起不来 / 窗口不出现 |
| WindowsApps 里的真实 exe | 进程存在但无窗口（缺包标识） |
| `IApplicationActivationManager` | `E_ACCESSDENIED`（0x80070005），默认桌面也一样 |
| Shell 激活 `shell:AppsFolder\...` | 能启动，但窗口只能落在用户桌面 |

所以对 Store 应用提供**兼容模式**（不是隔离，但尽量不打扰用户）：

```cmd
hdauto.exe store --aumid Microsoft.WindowsCalculator_8wekyb3d8bbwe!App ^
    --automation-id num7Button --state-id CalculatorResults --close
```

做的事：

1. 用 `shell:AppsFolder\<AUMID>` 激活应用（这是唯一可靠的启动方式）
2. 把窗口压到 **z 序最底层**（`SetWindowPos` + `HWND_BOTTOM` + 不激活），被其他窗口盖住
3. `PrintWindow(PW_RENDERFULLCONTENT)` 截图 —— WinUI3 的内容能正常抓到
4. 用 **UIAutomation** 找控件并 `Invoke`（不依赖焦点，UWP 唯一的可靠输入方式）
5. 再截图 diff + 读状态元素（如计算器显示区）做双重验证

实测输出：

```
window: ApplicationFrameWindow title="Calculator"
state0 : Display is 0
element: name="Seven" type=ControlType.Button id=num7Button
invoked=True
state1 : Display is 7
pixel diff : 6547 px (1.61%)
state changed: YES
RESULT: PASS (store app driven without stealing focus)
```

### Store 兼容模式的两条硬限制

- **窗口在 z 序底层时截图是实时的**；移到屏幕外（`--offscreen`）后 UIA 操作仍生效，
  但 DWM 不再刷新画面，`PrintWindow` 会拿到旧帧 —— 要看画面就别移出屏幕。
- 用户把其他窗口全最小化时，底层窗口可能露出来。要绝对不可见，只能换独立会话/虚拟机。

## 三、命令一览

```cmd
:: 隐藏桌面
hdauto.exe demo   [--app notepad|self|<exe>|aumid:<AppID>] [--text "..."] [--out dir]
                  [--method printwindow|bitblt] [--width N --height N] [--keep]
hdauto.exe probe  --app <exe>|aumid:<AppID> [--wait 8] [--out dir] [--kill]
hdauto.exe launch --desktop NAME --app <exe> [--args "..."] [--hold]
hdauto.exe list   --desktop NAME
hdauto.exe shot   --desktop NAME --out file.png [--method printwindow|bitblt]
hdauto.exe click  --desktop NAME [--hwnd 0x1234 | --title 文本] --x N --y N
hdauto.exe type   --desktop NAME [--hwnd 0x1234 | --title 文本] --text "..." [--edit]
hdauto.exe gettext --desktop NAME [--hwnd 0x1234 | --title 文本] [--edit]
hdauto.exe diff   --a a.png --b b.png [--out diff.png]

:: 默认桌面上的窗口（Store 兼容 / 调试）
hdauto.exe activate --aumid <AppID> [--args "..."] [--pidfile f] [--hold 20]
hdauto.exe store  --aumid <AppID> [--automation-id X|--name X] [--state-id ID]
                  [--out dir] [--close] [--offscreen]
hdauto.exe shotwin --pid N | --hwnd 0x1234 | --title 文本 --out file.png
hdauto.exe find   --title 文本 [--class 类名]
hdauto.exe uia    --hwnd 0x1234 | --title 文本 [--dump [--depth N]]
                  [--name X | --automation-id X] [--invoke]
hdauto.exe movewin --hwnd 0x1234 [--x N --y N] [--bottom] [--w N --h N]
hdauto.exe closewin --hwnd 0x1234
```

## 四、设计取舍

- **不使用 `SendInput`**：对隐藏桌面无效，还会动到真实鼠标键盘。
- **不依赖输入焦点**：隐藏桌面窗口拿不到真实焦点，消息直接投递给目标控件。
- **输入分两档**：
  - 经典 Win32：`PostMessage` 鼠标 `WM_LBUTTONDOWN/UP` + `WM_CHAR`
  - UWP / 自绘：`UIAutomation` 的 Invoke / Toggle / Selection / Value 模式
- **截图分两档**：
  - `printwindow`：逐窗口渲染，保留真实坐标，Win32 和 WinUI3 都可用
  - `bitblt`：新线程 `SetThreadDesktop` 后抓屏，部分场景更接近真实画面
- **验证是双保险**：像素 diff（输出红色差分图）+ 文本/状态回读。

## 五、文件

```
HdAuto.cs       全部实现（Win32 interop + 截图 + 输入 + UIA + diff + CLI）
build.cmd       一键编译（引用 System.Drawing + UIAutomation）
ocr_boxes.py    辅助脚本：对截图跑 RapidOCR 并输出文字+坐标（需要带 rapidocr 的 Python）
hdauto.exe      编译产物
shots/          截图与差分图
```

## 六、下一步

1. **识别驱动点击**：用 OCR 的框（`ocr_boxes.py` 已能输出坐标）替代固定坐标
2. **画面稳定等待**：连续两帧 diff ≈ 0 再动作（`store` 里已有窗口矩形稳定等待）
3. **组合键**：用 `WM_COPY/WM_PASTE` 等语义消息，而不是硬发 Ctrl+C
4. **常驻服务**：一个进程持有桌面句柄，对外提供 HTTP/JSON，供 Aaim 直接调用
