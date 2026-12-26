// HdAuto - hidden desktop automation prototype (Windows)
// Build:  C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe /nologo /target:exe /platform:x64 /out:hdauto.exe HdAuto.cs /r:System.Drawing.dll
// C# 5 syntax only (in-box csc).

using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Imaging;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;
using System.Windows.Automation;
using System.Web.Script.Serialization;

namespace HdAuto
{
    internal static class Native
    {
        public const uint GENERIC_ALL = 0x10000000;
        public const uint DESKTOP_ALL_ACCESS = 0x000F01FF;

        public const uint WM_SETTEXT = 0x000C;
        public const uint WM_GETTEXT = 0x000D;
        public const uint WM_GETTEXTLENGTH = 0x000E;
        public const uint WM_CLOSE = 0x0010;
        public const uint WM_MOUSEMOVE = 0x0200;
        public const uint WM_LBUTTONDOWN = 0x0201;
        public const uint WM_LBUTTONUP = 0x0202;
        public const uint WM_CHAR = 0x0102;
        public const uint WM_LBUTTONDBLCLK = 0x0203;
        public const uint WM_KEYDOWN = 0x0100;
        public const uint WM_KEYUP = 0x0101;
        public const uint WM_COPY = 0x0301;
        public const uint WM_PASTE = 0x0302;
        public const uint EM_SETSEL = 0x00B1;

        public const int MK_LBUTTON = 0x0001;
        public const uint PW_RENDERFULLCONTENT = 2;
        public const int SRCCOPY = 0x00CC0020;

        public const int WS_CHILD = 0x40000000;
        public const int WS_VISIBLE = 0x10000000;
        public const int WS_VSCROLL = 0x00200000;
        public const int WS_OVERLAPPEDWINDOW = 0x00CF0000;
        public const int WS_EX_CLIENTEDGE = 0x00000200;
        public const int ES_MULTILINE = 0x0004;
        public const int ES_AUTOVSCROLL = 0x0040;
        public const int WS_TABSTOP = 0x00010000;
        public const int SW_SHOW = 5;
        public const uint STARTF_USESHOWWINDOW = 0x00000001;

        [StructLayout(LayoutKind.Sequential)]
        public struct RECT { public int Left, Top, Right, Bottom; }
        [StructLayout(LayoutKind.Sequential)]
        public struct POINT { public int X, Y; }

        [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
        public struct STARTUPINFO
        {
            public int cb;
            public string lpReserved;
            public string lpDesktop;
            public string lpTitle;
            public int dwX, dwY, dwXSize, dwYSize, dwXCountChars, dwYCountChars, dwFillAttribute;
            public uint dwFlags;
            public short wShowWindow;
            public short cbReserved2;
            public IntPtr lpReserved2;
            public IntPtr hStdInput, hStdOutput, hStdError;
        }

        [StructLayout(LayoutKind.Sequential)]
        public struct PROCESS_INFORMATION
        {
            public IntPtr hProcess, hThread;
            public uint dwProcessId, dwThreadId;
        }

        [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
        public struct WNDCLASSEX
        {
            public uint cbSize;
            public uint style;
            public IntPtr lpfnWndProc;
            public int cbClsExtra;
            public int cbWndExtra;
            public IntPtr hInstance;
            public IntPtr hIcon;
            public IntPtr hCursor;
            public IntPtr hbrBackground;
            public string lpszMenuName;
            public string lpszClassName;
            public IntPtr hIconSm;
        }

        public delegate bool EnumWindowsProc(IntPtr hWnd, IntPtr lParam);
        public delegate IntPtr WndProcDelegate(IntPtr hWnd, uint msg, IntPtr wParam, IntPtr lParam);

        [DllImport("user32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
        public static extern IntPtr CreateDesktop(string lpszDesktop, IntPtr lpszDevice, IntPtr pDevmode, int dwFlags, uint dwDesiredAccess, IntPtr lpsa);

        [DllImport("user32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
        public static extern IntPtr OpenDesktop(string lpszDesktop, uint dwFlags, bool fInherit, uint dwDesiredAccess);

        [DllImport("user32.dll", SetLastError = true)]
        public static extern bool CloseDesktop(IntPtr hDesktop);

        [DllImport("user32.dll", SetLastError = true)]
        public static extern bool SetThreadDesktop(IntPtr hDesktop);

        [DllImport("user32.dll", SetLastError = true)]
        public static extern bool EnumDesktopWindows(IntPtr hDesktop, EnumWindowsProc lpfn, IntPtr lParam);

        [DllImport("user32.dll", SetLastError = true)]
        public static extern bool EnumWindows(EnumWindowsProc lpfn, IntPtr lParam);

        [DllImport("user32.dll", SetLastError = true)]
        public static extern bool EnumChildWindows(IntPtr hWndParent, EnumWindowsProc lpfn, IntPtr lParam);

        [DllImport("user32.dll")]
        public static extern bool IsWindowVisible(IntPtr hWnd);

        [DllImport("user32.dll", CharSet = CharSet.Unicode)]
        public static extern int GetWindowText(IntPtr hWnd, StringBuilder s, int nMaxCount);

        [DllImport("user32.dll", CharSet = CharSet.Unicode)]
        public static extern int GetWindowTextLength(IntPtr hWnd);

        [DllImport("user32.dll", CharSet = CharSet.Unicode)]
        public static extern int GetClassName(IntPtr hWnd, StringBuilder s, int nMaxCount);

        [DllImport("user32.dll")]
        public static extern bool GetWindowRect(IntPtr hWnd, out RECT r);

        [DllImport("user32.dll")]
        public static extern bool GetClientRect(IntPtr hWnd, out RECT r);

        [DllImport("user32.dll")]
        public static extern bool ClientToScreen(IntPtr hWnd, ref POINT lpPoint);

        [DllImport("user32.dll")]
        public static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint pid);

        [DllImport("user32.dll")]
        public static extern bool SetProcessDPIAware();

        [DllImport("user32.dll", EntryPoint = "GetWindowLongPtrW")]
        public static extern IntPtr GetWindowLongPtr(IntPtr hWnd, int nIndex);

        public const int GWL_EXSTYLE = -20;
        public const long WS_EX_TOOLWINDOW = 0x00000080L;

        [DllImport("kernel32.dll", SetLastError = true)]
        public static extern IntPtr OpenProcess(uint access, bool inherit, uint pid);

        [DllImport("psapi.dll", SetLastError = true)]
        public static extern bool EnumProcessModules(IntPtr hProcess, [Out] IntPtr[] lphModule, uint cb, out uint lpcbNeeded);

        [DllImport("psapi.dll", CharSet = CharSet.Unicode)]
        public static extern uint GetModuleBaseName(IntPtr hProcess, IntPtr hModule, StringBuilder lpBaseName, uint nSize);

        [DllImport("user32.dll")]
        public static extern IntPtr GetForegroundWindow();

        [DllImport("user32.dll", SetLastError = true)]
        public static extern bool PrintWindow(IntPtr hWnd, IntPtr hdcBlt, uint nFlags);

        [DllImport("user32.dll")]
        public static extern IntPtr GetDC(IntPtr hWnd);

        [DllImport("user32.dll")]
        public static extern int ReleaseDC(IntPtr hWnd, IntPtr hDC);

        [DllImport("gdi32.dll")]
        public static extern bool BitBlt(IntPtr hdcDest, int x, int y, int w, int h, IntPtr hdcSrc, int sx, int sy, int rop);

        [DllImport("user32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
        public static extern bool PostMessage(IntPtr hWnd, uint msg, IntPtr wParam, IntPtr lParam);

        [DllImport("user32.dll", CharSet = CharSet.Unicode)]
        public static extern IntPtr SendMessage(IntPtr hWnd, uint msg, IntPtr wParam, StringBuilder lParam);

        [DllImport("user32.dll", CharSet = CharSet.Unicode)]
        public static extern IntPtr SendMessage(IntPtr hWnd, uint msg, IntPtr wParam, string lParam);

        [DllImport("user32.dll", CharSet = CharSet.Unicode)]
        public static extern IntPtr SendMessage(IntPtr hWnd, uint msg, IntPtr wParam, IntPtr lParam);

        [DllImport("user32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
        public static extern IntPtr SendMessageTimeout(IntPtr hWnd, uint msg, IntPtr wParam, IntPtr lParam, uint fuFlags, uint uTimeout, out IntPtr lpdwResult);

        [DllImport("kernel32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
        public static extern bool CreateProcess(string lpApplicationName, StringBuilder lpCommandLine,
            IntPtr lpProcessAttributes, IntPtr lpThreadAttributes, bool bInheritHandles, uint dwCreationFlags,
            IntPtr lpEnvironment, string lpCurrentDirectory, ref STARTUPINFO lpStartupInfo, out PROCESS_INFORMATION lpProcessInformation);

        [DllImport("kernel32.dll", SetLastError = true)]
        public static extern bool CloseHandle(IntPtr hObject);

        [DllImport("kernel32.dll", SetLastError = true)]
        public static extern bool TerminateProcess(IntPtr hProcess, uint uExitCode);

        [DllImport("kernel32.dll")]
        public static extern IntPtr GetModuleHandle(string lpModuleName);

        [DllImport("kernel32.dll")]
        public static extern uint GetCurrentProcessId();

        [DllImport("user32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
        public static extern ushort RegisterClassEx(ref WNDCLASSEX lpwcx);

        [DllImport("user32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
        public static extern IntPtr CreateWindowEx(int dwExStyle, string lpClassName, string lpWindowName,
            int dwStyle, int x, int y, int w, int h, IntPtr hWndParent, IntPtr hMenu, IntPtr hInstance, IntPtr lpParam);

        [DllImport("user32.dll")]
        public static extern IntPtr DefWindowProc(IntPtr hWnd, uint msg, IntPtr wParam, IntPtr lParam);

        [DllImport("user32.dll")]
        public static extern bool DestroyWindow(IntPtr hWnd);

        [DllImport("user32.dll")]
        public static extern bool ShowWindow(IntPtr hWnd, int nCmdShow);

        [DllImport("user32.dll")]
        public static extern bool UpdateWindow(IntPtr hWnd);

        [DllImport("user32.dll")]
        public static extern IntPtr GetMessage(out MSG lpMsg, IntPtr hWnd, uint wMsgFilterMin, uint wMsgFilterMax);

        [DllImport("user32.dll")]
        public static extern bool TranslateMessage(ref MSG lpMsg);

        [DllImport("user32.dll")]
        public static extern IntPtr DispatchMessage(ref MSG lpMsg);

        [DllImport("user32.dll")]
        public static extern bool PostQuitMessage(int nExitCode);

        [DllImport("user32.dll", SetLastError = true)]
        public static extern bool SwitchDesktop(IntPtr hDesktop);

        [DllImport("user32.dll", SetLastError = true)]
        public static extern IntPtr OpenInputDesktop(uint dwFlags, bool fInherit, uint dwDesiredAccess);

        public const uint DESKTOP_SWITCHDESKTOP = 0x0100;

        [DllImport("user32.dll", SetLastError = true)]
        public static extern bool SetForegroundWindow(IntPtr hWnd);

        [DllImport("user32.dll", SetLastError = true)]
        public static extern bool BringWindowToTop(IntPtr hWnd);

        [DllImport("user32.dll", SetLastError = true)]
        public static extern bool AttachThreadInput(uint idAttach, uint idAttachTo, bool fAttach);

        [DllImport("user32.dll")]
        public static extern void SwitchToThisWindow(IntPtr hWnd, bool fAltTab);

        [DllImport("user32.dll", SetLastError = true)]
        public static extern bool SetWindowPos(IntPtr hWnd, IntPtr hWndInsertAfter, int X, int Y, int cx, int cy, uint uFlags);

        public const uint SWP_NOSIZE = 0x0001;
        public const uint SWP_NOZORDER = 0x0004;
        public const uint SWP_NOACTIVATE = 0x0010;

        [StructLayout(LayoutKind.Sequential)]
        public struct MSG
        {
            public IntPtr hwnd;
            public uint message;
            public IntPtr wParam;
            public IntPtr lParam;
            public uint time;
            public int ptX, ptY;
        }

        // 用户对象名（用于确认当前线程在哪个桌面）
        public const int UOI_NAME = 2;

        [DllImport("user32.dll")]
        public static extern IntPtr GetThreadDesktop(uint dwThreadId);

        [DllImport("kernel32.dll")]
        public static extern uint GetCurrentThreadId();

        [DllImport("user32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
        public static extern bool GetUserObjectInformation(IntPtr hObj, int nIndex, StringBuilder pvInfo, int nLength, out int lpnLengthNeeded);
    }

    // IApplicationActivationManager：激活 MSIX / UWP 应用（Start 菜单里的 AppID）
    [ComImport, Guid("2e941141-7f97-4756-ba1d-9decde894a3d"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    internal interface IApplicationActivationManager
    {
        [PreserveSig] int ActivateApplication([MarshalAs(UnmanagedType.LPWStr)] string appUserModelId, [MarshalAs(UnmanagedType.LPWStr)] string arguments, int options, out uint processId);
        [PreserveSig] int ActivateForFile([MarshalAs(UnmanagedType.LPWStr)] string appUserModelId, IntPtr itemArray, [MarshalAs(UnmanagedType.LPWStr)] string verb, out uint processId);
        [PreserveSig] int ActivateForProtocol([MarshalAs(UnmanagedType.LPWStr)] string appUserModelId, IntPtr itemArray, out uint processId);
    }

    [ComImport, Guid("45BA127D-10A8-46EA-8AB7-56EA9078943C")]
    internal class ApplicationActivationManager
    {
    }

    internal sealed class WinInfo
    {
        public IntPtr Handle;
        public uint Pid;
        public string ClassName;
        public string Title;
        public Native.RECT Rect;
        public int Width { get { return Rect.Right - Rect.Left; } }
        public int Height { get { return Rect.Bottom - Rect.Top; } }
        public override string ToString()
        {
            return string.Format("0x{0:X} pid={1} cls={2} title=\"{3}\" rect=({4},{5})-({6},{7})",
                Handle.ToInt64(), Pid, ClassName, Title, Rect.Left, Rect.Top, Rect.Right, Rect.Bottom);
        }
    }

    internal sealed class Opts
    {
        public readonly Dictionary<string, string> Map = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        public bool Has(string k) { return Map.ContainsKey(k); }
        public string Get(string k, string def) { return Map.ContainsKey(k) ? Map[k] : def; }
        public int GetInt(string k, int def)
        {
            int v;
            if (Map.ContainsKey(k) && int.TryParse(Map[k], out v)) return v;
            return def;
        }
    }

    internal static class Program
    {
        private static string ExePath { get { return System.Reflection.Assembly.GetExecutingAssembly().Location; } }

        [STAThread]
        private static int Main(string[] args)
        {
            try { Console.OutputEncoding = Encoding.UTF8; } catch { }
            try { Native.SetProcessDPIAware(); } catch { }
            if (args.Length == 0) { Usage(); return 2; }

            string cmd = args[0].ToLowerInvariant();
            Opts o = new Opts();
            for (int i = 1; i < args.Length; i++)
            {
                string a = args[i];
                if (!a.StartsWith("--")) continue;
                string key = a.Substring(2);
                string val = "1";
                if (i + 1 < args.Length && !args[i + 1].StartsWith("--")) { val = args[i + 1]; i++; }
                o.Map[key] = val;
            }

            try
            {
                if (cmd == "demo") return Demo(o);
                if (cmd == "probe") return ProbeCmd(o);
                if (cmd == "store") return StoreCmd(o);
                if (cmd == "serve") return ServeCmd();
                if (cmd == "activate") return ActivateCmd(o);
                if (cmd == "launch") return LaunchCmd(o);
                if (cmd == "shot") return ShotCmd(o);
                if (cmd == "list") return ListCmd(o);
                if (cmd == "click") return ClickCmd(o);
                if (cmd == "type") return TypeCmd(o);
                if (cmd == "gettext") return GetTextCmd(o);
                if (cmd == "diff") return DiffCmd(o);
                if (cmd == "shotwin") return ShotWinCmd(o);
                if (cmd == "find") return FindCmd(o);
                if (cmd == "uia") return UiaCmd(o);
                if (cmd == "movewin") return MoveWinCmd(o);
                if (cmd == "closewin") return CloseWinCmd(o);
                if (cmd == "target") return RunTarget();
                Usage();
                return 2;
            }
            catch (Exception ex)
            {
                Console.Error.WriteLine("[ERROR] " + ex.Message);
                return 1;
            }
        }

        private static void Usage()
        {
            Console.WriteLine("HdAuto - hidden desktop automation prototype");
            Console.WriteLine();
            Console.WriteLine("  hdauto demo  [--app notepad|self|<exe>|aumid:<AppID>] [--text \"hi\"] [--out dir] [--method printwindow|bitblt] [--keep]");
            Console.WriteLine("  hdauto probe  --app <exe>|aumid:<AppID> [--wait 8] [--out dir]");
            Console.WriteLine("  hdauto store  --aumid <AppID> [--automation-id X|--name X] [--state-id ID] [--out dir] [--close] [--offscreen]");
            Console.WriteLine("  hdauto activate --aumid <AppID> [--args \"...\"] [--pidfile f] [--hold 20]");
            Console.WriteLine("  hdauto launch --desktop NAME --app <exe> [--args \"...\"] [--hold]");
            Console.WriteLine("  hdauto list   --desktop NAME");
            Console.WriteLine("  hdauto shot   --desktop NAME --out file.png [--method printwindow|bitblt] [--width N --height N]");
            Console.WriteLine("  hdauto click  --desktop NAME [--hwnd 0x1234 | --title text] --x N --y N");
            Console.WriteLine("  hdauto type   --desktop NAME [--hwnd 0x1234 | --title text] --text \"...\" [--edit]");
            Console.WriteLine("  hdauto gettext --desktop NAME [--hwnd 0x1234 | --title text] [--edit]");
            Console.WriteLine("  hdauto diff   --a a.png --b b.png [--out diff.png]");
            Console.WriteLine("  hdauto shotwin --pid N | --hwnd 0x1234 | --title text --out file.png");
            Console.WriteLine("  hdauto serve   :: JSON-line 常驻助手（供 Aaim 调用）");
            Console.WriteLine("  hdauto find   --title text [--class cls]");
            Console.WriteLine("  hdauto uia    --hwnd 0x1234 | --title text [--dump [--depth N]] [--name X|--automation-id X] [--invoke]");
            Console.WriteLine();
            Console.WriteLine("demo 会跑完整闭环：隐藏桌面启动 -> 截图 -> 点击/输入 -> 再截图 -> diff 校验。");
        }

        // ================= demo =================

        private static int Demo(Opts o)
        {
            string outDir = o.Get("out", Path.Combine(Path.GetDirectoryName(ExePath), "shots"));
            Directory.CreateDirectory(outDir);

            string desktopName = o.Get("desktop", "hdauto-demo-" + Process.GetCurrentProcess().Id);
            string app = o.Get("app", "notepad");
            string text = o.Get("text", "hello hidden desktop 123");
            string method = o.Get("method", "printwindow");

            Console.WriteLine("== hidden desktop demo ==");
            Console.WriteLine("desktop : " + desktopName);
            Console.WriteLine("app     : " + app);
            Console.WriteLine("method  : " + method);

            IntPtr hDesk = Native.CreateDesktop(desktopName, IntPtr.Zero, IntPtr.Zero, 0, Native.GENERIC_ALL, IntPtr.Zero);
            if (hDesk == IntPtr.Zero) throw new Win32Exception(Marshal.GetLastWin32Error(), "CreateDesktop failed");

            IntPtr fgBefore = Native.GetForegroundWindow();
            string fgTitleBefore = WindowTitle(fgBefore);

            Process proc = null;
            uint appPid = 0;
            string tempDoc = null;
            string titleHint = null;
            try
            {
                bool isAumid = app.StartsWith("aumid:", StringComparison.OrdinalIgnoreCase);
                HashSet<long> before = SnapshotDesktop(hDesk);
                if (isAumid)
                {
                    string aumid = app.Substring(6).Trim();
                    Console.WriteLine("aumid   : " + aumid);
                    Process helper;
                    appPid = LaunchAumid(desktopName, aumid, o.Get("args", null), out helper);
                    proc = helper;
                    Console.WriteLine("pid     : " + appPid + " (activated via app model)");
                }
                else
                {
                    string exe, appArgs;
                    ResolveApp(app, out exe, out appArgs);
                    // 记事本会恢复上次的多个标签页：给它一个专属临时文件，靠标题认准新窗口
                    if (string.Equals(app, "notepad", StringComparison.OrdinalIgnoreCase) ||
                        string.Equals(app, "notepad.exe", StringComparison.OrdinalIgnoreCase))
                    {
                        tempDoc = Path.Combine(Path.GetTempPath(), "hdauto-note-" + Process.GetCurrentProcess().Id + ".txt");
                        File.WriteAllText(tempDoc, "");
                        appArgs = "\"" + tempDoc + "\"";
                        titleHint = Path.GetFileName(tempDoc);
                    }
                    Console.WriteLine("exe     : " + exe);
                    proc = LaunchOnDesktop(desktopName, exe, appArgs);
                    appPid = (uint)proc.Id;
                    Console.WriteLine("pid     : " + proc.Id + (titleHint != null ? "  (new doc: " + titleHint + ")" : ""));
                }

                string fallback = null;
                IntPtr hwnd = WaitForTopWindow(hDesk, appPid, 12000, out fallback, before, titleHint);
                if (hwnd == IntPtr.Zero && appPid != 0)
                {
                    IntPtr userWnd = FindTopWindowOnDefaultDesktop(appPid);
                    if (userWnd != IntPtr.Zero)
                    {
                        Console.WriteLine("[warn] app window appeared on the USER desktop (not isolated)");
                        Console.WriteLine("[warn] window  : " + Describe(userWnd));
                        hwnd = userWnd;
                        fallback = "app window is on the user desktop";
                    }
                }
                if (hwnd == IntPtr.Zero && !string.Equals(app, "self", StringComparison.OrdinalIgnoreCase))
                {
                    Console.WriteLine("[warn] no window on hidden desktop for " + app);
                    try { if (proc.HasExited) Console.WriteLine("[warn] process exited, code " + proc.ExitCode); } catch { }
                    if (string.Equals(app, "notepad", StringComparison.OrdinalIgnoreCase))
                    {
                        Console.WriteLine("[warn] Win11 Notepad is the MSIX packaged app (Microsoft.WindowsNotepad)");
                        Console.WriteLine("[warn] it is single-instance and cannot create a window on a custom desktop");
                    }
                    if (fallback != null) Console.WriteLine("[warn] " + fallback);
                    Console.WriteLine("[warn] fallback to built-in target window (self)");
                    try { proc.Kill(); } catch { }
                    string selfExe, selfArgs;
                    ResolveApp("self", out selfExe, out selfArgs);
                    proc = LaunchOnDesktop(desktopName, selfExe, selfArgs);
                    appPid = (uint)proc.Id;
                    hwnd = WaitForTopWindow(hDesk, appPid, 12000, out fallback, before, null);
                }
                if (hwnd == IntPtr.Zero)
                {
                    string why = "";
                    try { if (proc.HasExited) why = " (process exited, code " + proc.ExitCode + ")"; } catch { }
                    Console.WriteLine("[debug] windows on hidden desktop:");
                    foreach (WinInfo w in EnumDesktopWindowsInfo(hDesk)) Console.WriteLine("  " + w);
                    throw new Exception("target window not found on hidden desktop" + why);
                }

                WinInfo main = Describe(hwnd);
                Console.WriteLine("window  : " + main);

                // 1) before
                string shot1 = Path.Combine(outDir, "01-before.png");
                ShotResult r1 = Capture(hDesk, method, o.GetInt("width", 1280), o.GetInt("height", 800), shot1);
                Console.WriteLine("shot1   : " + shot1 + "  (" + r1.Windows + " windows, " + r1.NonBlack + "% non-black)");

                // 2) find edit control / click / type
                IntPtr edit = FindEditOnDesktop(hDesk, appPid);
                if (edit == IntPtr.Zero) edit = FindEditChild(hwnd);
                Console.WriteLine("edit    : " + (edit == IntPtr.Zero ? "(none)" : "0x" + edit.ToInt64().ToString("X") + " cls=" + Describe(edit).ClassName));

                IntPtr typeTarget = edit != IntPtr.Zero ? edit : hwnd;
                byte[] bytes = Encoding.Unicode.GetBytes(text);
                ClickClient(hwnd, 30, 30);
                Thread.Sleep(120);
                for (int i = 0; i + 1 < bytes.Length; i += 2)
                {
                    char c = (char)(bytes[i] | (bytes[i + 1] << 8));
                    Native.PostMessage(typeTarget, Native.WM_CHAR, (IntPtr)c, (IntPtr)1);
                    Thread.Sleep(4);
                }
                Thread.Sleep(400);

                // 3) after
                string shot2 = Path.Combine(outDir, "02-after.png");
                ShotResult r2 = Capture(hDesk, method, o.GetInt("width", 1280), o.GetInt("height", 800), shot2);
                Console.WriteLine("shot2   : " + shot2 + "  (" + r2.Windows + " windows, " + r2.NonBlack + "% non-black)");

                // 4) verify: read back text + pixel diff
                string got = ReadText(typeTarget);
                DiffResult d = DiffFiles(shot1, shot2, Path.Combine(outDir, "03-diff.png"));

                Console.WriteLine();
                Console.WriteLine("== verification ==");
                Console.WriteLine("text expected : \"" + text + "\"");
                Console.WriteLine("text readback : \"" + got + "\"");
                Console.WriteLine("text match    : " + (got.IndexOf(text, StringComparison.Ordinal) >= 0 ? "YES" : "NO"));
                Console.WriteLine("pixel diff    : " + d.DiffPixels + " px (" + d.DiffPercent.ToString("0.00") + "%)  bbox=" + d.BBox);
                Console.WriteLine("visual change : " + (d.DiffPixels > 0 ? "YES" : "NO"));

                // 5) non-interference check
                IntPtr fgAfter = Native.GetForegroundWindow();
                bool sameFg = (fgBefore == fgAfter);
                bool leaked = AnyWindowOnDefaultDesktop(appPid);
                Console.WriteLine("foreground kept: " + (sameFg ? "YES" : "NO") + "  (\"" + fgTitleBefore + "\")");
                Console.WriteLine("leaked to user desktop: " + (leaked ? "YES" : "NO"));

                bool ok = d.DiffPixels > 0 && got.IndexOf(text, StringComparison.Ordinal) >= 0 && !leaked;
                Console.WriteLine();
                Console.WriteLine(ok ? "RESULT: PASS" : "RESULT: FAIL");

                if (o.Has("keep"))
                {
                    Console.WriteLine("[keep] press Enter to close desktop");
                    Console.ReadLine();
                }
                return ok ? 0 : 1;
            }
            finally
            {
                if (proc != null) { try { if (!proc.HasExited) proc.Kill(); } catch { } }
                KillDesktopProcesses(hDesk);
                if (tempDoc != null) { try { File.Delete(tempDoc); } catch { } }
                if (hDesk != IntPtr.Zero) Native.CloseDesktop(hDesk);
            }
        }

        private static void ResolveApp(string app, out string exe, out string args)
        {
            args = "";
            if (string.Equals(app, "self", StringComparison.OrdinalIgnoreCase)) { exe = ExePath; args = "target"; return; }
            if (string.Equals(app, "notepad", StringComparison.OrdinalIgnoreCase) ||
                string.Equals(app, "notepad.exe", StringComparison.OrdinalIgnoreCase))
            {
                exe = Path.Combine(Environment.SystemDirectory, "notepad.exe");
                return;
            }
            exe = app;
        }

        private static Process LaunchOnDesktop(string desktopName, string exe, string args)
        {
            Native.STARTUPINFO si = new Native.STARTUPINFO();
            si.cb = Marshal.SizeOf(typeof(Native.STARTUPINFO));
            si.lpDesktop = desktopName;
            si.dwFlags = Native.STARTF_USESHOWWINDOW;
            si.wShowWindow = (short)Native.SW_SHOW;

            StringBuilder cmdline = new StringBuilder("\"" + exe + "\"");
            if (!string.IsNullOrEmpty(args)) cmdline.Append(" ").Append(args);

            string workDir = Path.GetDirectoryName(exe);
            if (string.IsNullOrEmpty(workDir)) workDir = Environment.CurrentDirectory;

            string appName = exe.IndexOf('\\') >= 0 || exe.IndexOf('/') >= 0 ? exe : null;
            Native.PROCESS_INFORMATION pi;
            bool ok = Native.CreateProcess(appName, cmdline, IntPtr.Zero, IntPtr.Zero, false, 0, IntPtr.Zero, workDir, ref si, out pi);
            if (!ok) throw new Win32Exception(Marshal.GetLastWin32Error(), "CreateProcess failed for " + exe);
            Native.CloseHandle(pi.hThread);
            Native.CloseHandle(pi.hProcess);
            return Process.GetProcessById((int)pi.dwProcessId);
        }

        private static bool IsNoiseClass(string c)
        {
            if (string.IsNullOrEmpty(c)) return true;
            if (c == "Progman" || c == "WorkerW" || c == "Shell_TrayWnd" || c == "Shell_SecondaryTrayWnd") return true;
            if (c == "Windows.UI.Core.CoreWindow" || c == "ApplicationFrameWindow") return false;
            if (c == "UAC_InputIndicatorOverlayWnd" || c == "MSCTFIME UI" || c == "IME" || c == "Default IME") return true;
            if (c == "GDI+ Hook Window Class" || c == "TaskListThumbnailWnd") return true;
            if (c.IndexOf("InputIndicator", StringComparison.OrdinalIgnoreCase) >= 0) return true;
            return false;
        }

        private static List<WinInfo> EnumDesktopWindowsInfo(IntPtr hDesk)
        {
            List<WinInfo> wins = new List<WinInfo>();
            Native.EnumDesktopWindows(hDesk, delegate(IntPtr h, IntPtr l)
            {
                if (Native.IsWindowVisible(h)) wins.Add(Describe(h));
                return true;
            }, IntPtr.Zero);
            return wins;
        }

        private static HashSet<long> SnapshotDesktop(IntPtr desk)
        {
            HashSet<long> set = new HashSet<long>();
            if (desk == IntPtr.Zero) return set;
            foreach (WinInfo w in EnumDesktopWindowsInfo(desk)) set.Add(w.Handle.ToInt64());
            return set;
        }

        private static IntPtr WaitForTopWindow(IntPtr hDesk, uint pid, int timeoutMs, out string note, HashSet<long> before, string titleHint = null)
        {
            note = null;
            IntPtr bestOverall = IntPtr.Zero;
            long bestOverallScore = -1;
            Stopwatch sw = Stopwatch.StartNew();
            while (sw.ElapsedMilliseconds < timeoutMs)
            {
                IntPtr best = IntPtr.Zero;
                long bestScore = -1;
                bool hintHit = false;
                foreach (WinInfo w in EnumDesktopWindowsInfo(hDesk))
                {
                    if (IsNoiseClass(w.ClassName)) continue;
                    if (w.Width < 120 || w.Height < 60) continue;

                    bool samePid = w.Pid == pid;
                    bool isNew = before == null || !before.Contains(w.Handle.ToInt64());
                    // 打包应用(MSIX)会由另一个进程创建窗口，所以“新出现”也算命中
                    if (!samePid && !isNew) continue;

                    long score = (long)w.Width * w.Height;
                    if (samePid) score += 200000000L;          // 同进程最优先
                    if (!string.IsNullOrEmpty(w.Title)) score += 50000000L;
                    bool hintMatch = !string.IsNullOrEmpty(titleHint) &&
                        w.Title.IndexOf(titleHint, StringComparison.OrdinalIgnoreCase) >= 0;
                    if (hintMatch) { score += 400000000L; hintHit = true; }
                    if (score > bestScore) { bestScore = score; best = w.Handle; }
                }

                if (best != IntPtr.Zero && bestScore > bestOverallScore)
                {
                    bestOverallScore = bestScore;
                    bestOverall = best;
                }
                // 指定了文件名时，必须等到标题匹配的窗口（记事本会先恢复旧标签页）
                if (best != IntPtr.Zero && (string.IsNullOrEmpty(titleHint) || hintHit)) return best;

                if (AnyWindowOnDefaultDesktop(pid)) { note = "a window of this process appeared on the USER desktop (single-instance app?)"; }
                Thread.Sleep(250);
            }
            return bestOverall;
        }

        // 关掉隐藏桌面上的所有窗口/进程：打包应用由另一个进程持有窗口，只杀 launcher 会漏
        private static void KillDesktopProcesses(IntPtr desk)
        {
            if (desk == IntPtr.Zero) return;
            HashSet<uint> pids = new HashSet<uint>();
            foreach (WinInfo w in EnumDesktopWindowsInfo(desk)) pids.Add(w.Pid);
            foreach (uint p in pids)
            {
                try { Process.GetProcessById((int)p).Kill(); } catch { }
            }
        }

        private static bool AnyWindowOnDefaultDesktop(uint pid)
        {
            bool hit = false;
            Native.EnumWindows(delegate(IntPtr h, IntPtr l)
            {
                uint p; Native.GetWindowThreadProcessId(h, out p);
                if (p == pid && Native.IsWindowVisible(h)) { hit = true; return false; }
                return true;
            }, IntPtr.Zero);
            return hit;
        }

        // ---- MSIX / UWP：通过 AppID 激活 ----

        private static string CurrentDesktopName()
        {
            try
            {
                StringBuilder sb = new StringBuilder(256);
                int need;
                Native.GetUserObjectInformation(Native.GetThreadDesktop(Native.GetCurrentThreadId()),
                    Native.UOI_NAME, sb, sb.Capacity * 2, out need);
                return sb.ToString();
            }
            catch { return "?"; }
        }

        private static int ActivateCmd(Opts o)
        {
            string aumid = Require(o, "aumid");
            uint pid;
            IApplicationActivationManager aam = (IApplicationActivationManager)new ApplicationActivationManager();
            int hr = aam.ActivateApplication(aumid, o.Get("args", null), 6, out pid); // 6 = NoErrorUI|NoSplashScreen
            if (hr < 0)
            {
                Console.Error.WriteLine("[activate] hr=0x" + hr.ToString("X8"));
                Marshal.ThrowExceptionForHR(hr);
            }
            Console.WriteLine("aumid=" + aumid + " pid=" + pid + " desktop=" + CurrentDesktopName());
            if (o.Has("pidfile"))
            {
                try { File.WriteAllText(o.Get("pidfile", ""), pid.ToString()); } catch { }
            }
            if (o.Has("hold")) Thread.Sleep(o.GetInt("hold", 20) * 1000);
            return 0;
        }

        private static uint LaunchAumid(string desktopName, string aumid, string args, out Process helper)
        {
            string pidFile = Path.Combine(Path.GetTempPath(), "hdauto-pid-" + Guid.NewGuid().ToString("N") + ".txt");
            StringBuilder a = new StringBuilder();
            a.Append("activate --aumid \"").Append(aumid).Append("\"");
            a.Append(" --pidfile \"").Append(pidFile).Append("\" --hold 30");
            if (!string.IsNullOrEmpty(args)) a.Append(" --args \"").Append(args).Append("\"");

            helper = LaunchOnDesktop(desktopName, ExePath, a.ToString());

            uint pid = 0;
            for (int i = 0; i < 80; i++)
            {
                if (File.Exists(pidFile))
                {
                    string s = "";
                    try { s = File.ReadAllText(pidFile).Trim(); } catch { }
                    uint p;
                    if (uint.TryParse(s, out p) && p != 0) { pid = p; break; }
                }
                try { if (helper.HasExited) break; } catch { }
                Thread.Sleep(250);
            }
            try { File.Delete(pidFile); } catch { }
            return pid;
        }

        private static List<WinInfo> ListWindowsForPid(IntPtr hDesk, uint pid)
        {
            List<WinInfo> list = new List<WinInfo>();
            Native.EnumWindowsProc cb = delegate(IntPtr h, IntPtr l)
            {
                uint p; Native.GetWindowThreadProcessId(h, out p);
                if (p == pid && Native.IsWindowVisible(h)) list.Add(Describe(h));
                return true;
            };
            if (hDesk == IntPtr.Zero) Native.EnumWindows(cb, IntPtr.Zero);
            else Native.EnumDesktopWindows(hDesk, cb, IntPtr.Zero);
            return list;
        }

        private static IntPtr FindTopWindowOnDefaultDesktop(uint pid)
        {
            IntPtr found = IntPtr.Zero;
            long best = -1;
            Native.EnumWindows(delegate(IntPtr h, IntPtr l)
            {
                uint p; Native.GetWindowThreadProcessId(h, out p);
                if (p != pid || !Native.IsWindowVisible(h)) return true;
                Native.RECT r;
                if (!Native.GetWindowRect(h, out r)) return true;
                int w = r.Right - r.Left, hh = r.Bottom - r.Top;
                if (w < 120 || hh < 60) return true;
                StringBuilder cls = new StringBuilder(256);
                Native.GetClassName(h, cls, 256);
                if (IsNoiseClass(cls.ToString())) return true;
                long score = (long)w * hh;
                if (score > best) { best = score; found = h; }
                return true;
            }, IntPtr.Zero);
            return found;
        }

        private static int ProbeCmd(Opts o)
        {
            string app = Require(o, "app");
            string desktopName = o.Get("desktop", "hdauto-probe-" + Process.GetCurrentProcess().Id);
            string outDir = o.Get("out", Path.Combine(Path.GetDirectoryName(ExePath), "shots"));
            Directory.CreateDirectory(outDir);

            Console.WriteLine("== probe ==");
            Console.WriteLine("app     : " + app);
            Console.WriteLine("desktop : " + desktopName);

            IntPtr hDesk = Native.CreateDesktop(desktopName, IntPtr.Zero, IntPtr.Zero, 0, Native.GENERIC_ALL, IntPtr.Zero);
            if (hDesk == IntPtr.Zero) throw new Win32Exception(Marshal.GetLastWin32Error(), "CreateDesktop failed");

            Process proc = null;
            uint pid = 0;
            try
            {
                HashSet<long> before = SnapshotDesktop(hDesk);
                if (app.StartsWith("aumid:", StringComparison.OrdinalIgnoreCase))
                {
                    Process helper;
                    pid = LaunchAumid(desktopName, app.Substring(6).Trim(), o.Get("args", null), out helper);
                    proc = helper;
                }
                else
                {
                    string exe, a;
                    ResolveApp(app, out exe, out a);
                    proc = LaunchOnDesktop(desktopName, exe, a);
                    pid = (uint)proc.Id;
                }
                Console.WriteLine("pid     : " + pid);
                Thread.Sleep(o.GetInt("wait", 8) * 1000);

                List<WinInfo> hiddenAll = EnumDesktopWindowsInfo(hDesk);
                List<WinInfo> hidden = new List<WinInfo>();
                foreach (WinInfo w in hiddenAll)
                {
                    if (IsNoiseClass(w.ClassName)) continue;
                    if (w.Pid == pid || !before.Contains(w.Handle.ToInt64())) hidden.Add(w);
                }
                List<WinInfo> user = ListWindowsForPid(IntPtr.Zero, pid);
                Console.WriteLine("hidden desktop windows: " + hidden.Count);
                foreach (WinInfo w in hidden) Console.WriteLine("  " + w);
                Console.WriteLine("user desktop windows  : " + user.Count);
                foreach (WinInfo w in user) Console.WriteLine("  " + w);

                string shot = Path.Combine(outDir, "probe-" + pid + ".png");
                ShotResult r = Capture(hDesk, o.Get("method", "printwindow"), 1280, 800, shot);
                Console.WriteLine("screenshot: " + shot + " windows=" + r.Windows + " nonBlack=" + r.NonBlack + "%");

                Console.WriteLine();
                if (hidden.Count > 0) Console.WriteLine("VERDICT: OK - app runs on the hidden desktop");
                else if (user.Count > 0) Console.WriteLine("VERDICT: NOT ISOLATED - app opened on the user desktop");
                else Console.WriteLine("VERDICT: NO WINDOW - app refused to start on a custom desktop");

                if (o.Has("kill") && pid != 0)
                {
                    try { Process.GetProcessById((int)pid).Kill(); Console.WriteLine("killed pid " + pid); } catch { }
                }
                return (hidden.Count > 0) ? 0 : 1;
            }
            finally
            {
                if (proc != null) { try { if (!proc.HasExited) proc.Kill(); } catch { } }
                if (hDesk != IntPtr.Zero) Native.CloseDesktop(hDesk);
            }
        }

        private static WinInfo Describe(IntPtr h)
        {
            WinInfo w = new WinInfo();
            w.Handle = h;
            uint pid; Native.GetWindowThreadProcessId(h, out pid); w.Pid = pid;
            StringBuilder cls = new StringBuilder(256); Native.GetClassName(h, cls, 256); w.ClassName = cls.ToString();
            w.Title = WindowTitle(h);
            Native.RECT r; Native.GetWindowRect(h, out r); w.Rect = r;
            return w;
        }

        private static string WindowTitle(IntPtr h)
        {
            if (h == IntPtr.Zero) return "";
            StringBuilder sb = new StringBuilder(512);
            Native.GetWindowText(h, sb, sb.Capacity);
            return sb.ToString();
        }

        private static IntPtr FindChildByClass(IntPtr parent, string cls)
        {
            IntPtr found = IntPtr.Zero;
            Native.EnumChildWindows(parent, delegate(IntPtr h, IntPtr l)
            {
                StringBuilder sb = new StringBuilder(256);
                Native.GetClassName(h, sb, 256);
                if (string.Equals(sb.ToString(), cls, StringComparison.OrdinalIgnoreCase)) { found = h; return false; }
                return true;
            }, IntPtr.Zero);
            return found;
        }

        // 找可编辑控件：EDIT 或 RichEdit 系列
        private static IntPtr FindEditChild(IntPtr parent)
        {
            IntPtr found = IntPtr.Zero;
            Native.EnumChildWindows(parent, delegate(IntPtr h, IntPtr l)
            {
                StringBuilder sb = new StringBuilder(256);
                Native.GetClassName(h, sb, 256);
                string c = sb.ToString();
                if (string.Equals(c, "Edit", StringComparison.OrdinalIgnoreCase) ||
                    c.StartsWith("RichEdit", StringComparison.OrdinalIgnoreCase))
                {
                    if (Native.IsWindowVisible(h)) { found = h; return false; }
                }
                return true;
            }, IntPtr.Zero);
            return found;
        }

        // 在整个隐藏桌面里找该进程的输入框（主窗口可能只是外层壳）
        private static IntPtr FindEditOnDesktop(IntPtr hDesk, uint pid)
        {
            IntPtr found = IntPtr.Zero;
            Native.EnumDesktopWindows(hDesk, delegate(IntPtr h, IntPtr l)
            {
                uint p; Native.GetWindowThreadProcessId(h, out p);
                if (p != pid) return true;
                IntPtr e = FindEditChild(h);
                if (e != IntPtr.Zero) { found = e; return false; }
                return true;
            }, IntPtr.Zero);
            return found;
        }

        // ================= capture =================

        private sealed class ShotResult { public int Windows; public int NonBlack; }

        private sealed class Shot
        {
            public Bitmap Image;
            public int Windows;
            public int NonBlack;
            public int OffsetX;
            public int OffsetY;
            public bool Blank;
        }

        private static ShotResult Capture(IntPtr hDesk, string method, int width, int height, string outFile)
        {
            Shot s = method == "bitblt" ? CaptureBitBlt(hDesk, width, height) : CapturePrintWindow(hDesk, width, height);
            using (s.Image) { s.Image.Save(outFile, ImageFormat.Png); }
            ShotResult r = new ShotResult();
            r.Windows = s.Windows; r.NonBlack = s.NonBlack;
            return r;
        }

        private static Shot CapturePrintWindow(IntPtr hDesk, int fallbackW, int fallbackH)
        {
            List<WinInfo> wins = new List<WinInfo>();
            Native.EnumDesktopWindows(hDesk, delegate(IntPtr h, IntPtr l)
            {
                if (!Native.IsWindowVisible(h)) return true;
                Native.RECT r;
                if (!Native.GetWindowRect(h, out r)) return true;
                if (r.Right - r.Left <= 0 || r.Bottom - r.Top <= 0) return true;
                StringBuilder cls = new StringBuilder(256);
                Native.GetClassName(h, cls, 256);
                string c = cls.ToString();
                if (c == "Progman" || c == "WorkerW" || c == "Shell_TrayWnd" || c == "Windows.UI.Core.CoreWindow") return true;
                WinInfo w = new WinInfo();
                w.Handle = h; w.ClassName = c; w.Title = WindowTitle(h); w.Rect = r;
                uint pid; Native.GetWindowThreadProcessId(h, out pid); w.Pid = pid;
                wins.Add(w);
                return true;
            }, IntPtr.Zero);

            int minX = int.MaxValue, minY = int.MaxValue, maxX = int.MinValue, maxY = int.MinValue;
            foreach (WinInfo w in wins)
            {
                if (w.Rect.Left < minX) minX = w.Rect.Left;
                if (w.Rect.Top < minY) minY = w.Rect.Top;
                if (w.Rect.Right > maxX) maxX = w.Rect.Right;
                if (w.Rect.Bottom > maxY) maxY = w.Rect.Bottom;
            }
            int cw, ch;
            if (wins.Count == 0) { minX = 0; minY = 0; cw = fallbackW; ch = fallbackH; }
            else
            {
                cw = Math.Max(1, maxX - minX); ch = Math.Max(1, maxY - minY);
                if (cw > 3840) cw = 3840;
                if (ch > 2160) ch = 2160;
            }

            Bitmap canvas = new Bitmap(cw, ch, PixelFormat.Format32bppArgb);
            using (Graphics g = Graphics.FromImage(canvas))
            {
                g.Clear(Color.Black);
                // EnumDesktopWindows returns top-most first: draw bottom-up
                for (int i = wins.Count - 1; i >= 0; i--)
                {
                    WinInfo w = wins[i];
                    int ww = w.Width, wh = w.Height;
                    if (ww <= 0 || wh <= 0 || ww > 3840 || wh > 2160) continue;
                    using (Bitmap bmp = new Bitmap(ww, wh, PixelFormat.Format32bppArgb))
                    {
                        using (Graphics bg = Graphics.FromImage(bmp))
                        {
                            IntPtr hdc = bg.GetHdc();
                            try { Native.PrintWindow(w.Handle, hdc, Native.PW_RENDERFULLCONTENT); }
                            finally { bg.ReleaseHdc(hdc); }
                        }
                        g.DrawImage(bmp, new Point(w.Rect.Left - minX, w.Rect.Top - minY));
                    }
                }
            }

            Shot s = new Shot();
            s.Image = canvas;
            s.Windows = wins.Count;
            s.NonBlack = NonBlackPercent(canvas);
            s.OffsetX = minX;
            s.OffsetY = minY;
            return s;
        }

        private static Shot CaptureBitBlt(IntPtr hDesk, int width, int height)
        {
            Shot result = null;
            Exception err = null;
            Thread t = new Thread(delegate()
            {
                try
                {
                    if (!Native.SetThreadDesktop(hDesk)) throw new Win32Exception(Marshal.GetLastWin32Error(), "SetThreadDesktop failed");
                    using (Bitmap bmp = new Bitmap(width, height, PixelFormat.Format32bppArgb))
                    {
                        using (Graphics g = Graphics.FromImage(bmp))
                        {
                            IntPtr dst = g.GetHdc();
                            IntPtr src = Native.GetDC(IntPtr.Zero);
                            Native.BitBlt(dst, 0, 0, width, height, src, 0, 0, Native.SRCCOPY);
                            Native.ReleaseDC(IntPtr.Zero, src);
                            g.ReleaseHdc(dst);
                        }
                        Shot s = new Shot();
                        s.Image = (Bitmap)bmp.Clone();
                        s.Windows = 0;
                        s.NonBlack = NonBlackPercent(s.Image);
                        result = s;
                    }
                }
                catch (Exception ex) { err = ex; }
            });
            t.IsBackground = true;
            t.Start();
            t.Join();
            if (err != null) throw err;
            return result;
        }

        private static int NonBlackPercent(Bitmap bmp)
        {
            int step = Math.Max(1, (bmp.Width * bmp.Height) / 40000);
            int total = 0, nonBlack = 0;
            for (int i = 0; i < bmp.Width * bmp.Height; i += step)
            {
                int x = i % bmp.Width, y = i / bmp.Width;
                Color c = bmp.GetPixel(x, y);
                total++;
                if (c.R > 8 || c.G > 8 || c.B > 8) nonBlack++;
            }
            return total == 0 ? 0 : (int)(100.0 * nonBlack / total);
        }

        // ================= diff =================

        private sealed class DiffResult { public int DiffPixels; public double DiffPercent; public string BBox = "none"; }

        private static DiffResult DiffFiles(string a, string b, string outFile)
        {
            using (Bitmap ia = new Bitmap(a))
            using (Bitmap ib = new Bitmap(b))
            {
                return DiffBitmaps(ia, ib, outFile);
            }
        }

        private static DiffResult DiffBitmaps(Bitmap ia, Bitmap ib, string outFile)
        {
            int w = Math.Min(ia.Width, ib.Width);
            int h = Math.Min(ia.Height, ib.Height);
            DiffResult r = new DiffResult();
            int minX = int.MaxValue, minY = int.MaxValue, maxX = int.MinValue, maxY = int.MinValue;

            Bitmap vis = outFile != null ? new Bitmap(w, h, PixelFormat.Format32bppArgb) : null;
            try
            {
                for (int y = 0; y < h; y++)
                {
                    for (int x = 0; x < w; x++)
                    {
                        Color ca = ia.GetPixel(x, y);
                        Color cb = ib.GetPixel(x, y);
                        int d = Math.Abs(ca.R - cb.R) + Math.Abs(ca.G - cb.G) + Math.Abs(ca.B - cb.B);
                        bool diff = d > 24;
                        if (diff)
                        {
                            r.DiffPixels++;
                            if (x < minX) minX = x;
                            if (y < minY) minY = y;
                            if (x > maxX) maxX = x;
                            if (y > maxY) maxY = y;
                        }
                        if (vis != null) vis.SetPixel(x, y, diff ? Color.Red : Color.FromArgb(40, ca));
                    }
                }
                if (r.DiffPixels > 0) r.BBox = "(" + minX + "," + minY + ")-(" + maxX + "," + maxY + ")";
                r.DiffPercent = (w * h) == 0 ? 0 : 100.0 * r.DiffPixels / (w * h);
                if (vis != null) vis.Save(outFile, ImageFormat.Png);
            }
            finally
            {
                if (vis != null) vis.Dispose();
            }
            return r;
        }

        // ================= message-level input =================

        private static void ClickClient(IntPtr hwnd, int x, int y)
        {
            IntPtr lp = (IntPtr)((y << 16) | (x & 0xFFFF));
            Native.PostMessage(hwnd, Native.WM_MOUSEMOVE, IntPtr.Zero, lp);
            Native.PostMessage(hwnd, Native.WM_LBUTTONDOWN, (IntPtr)Native.MK_LBUTTON, lp);
            Native.PostMessage(hwnd, Native.WM_LBUTTONUP, IntPtr.Zero, lp);
        }

        private static string ReadText(IntPtr hwnd)
        {
            int len = (int)Native.SendMessage(hwnd, Native.WM_GETTEXTLENGTH, IntPtr.Zero, IntPtr.Zero);
            if (len <= 0) return "";
            if (len > 65536) len = 65536;
            StringBuilder sb = new StringBuilder(len + 2);
            Native.SendMessage(hwnd, Native.WM_GETTEXT, (IntPtr)(len + 1), sb);
            return sb.ToString();
        }

        // ================= JSON-line 常驻助手（Aaim 集成用） =================
        // 协议与 win/hidden_desktop.ps1 相同：每行一个 JSON 请求，回复一行 JSON。

        private sealed class ServeState
        {
            public IntPtr Desk;
            public string DeskName;
            public Process Target;
            public uint Pid;
            public Bitmap Last;
            public int OffX, OffY;
            public IntPtr LastHwnd;
            public IntPtr StoreHwnd;
            public AutomationElement StoreRoot;
            public Bitmap StoreLast;
            public IntPtr InputDesk;   // 切换前的输入桌面，用于 hide 切回来
            public string LastExe = "";
            public string LastArgs = "";
            public string Mode = "hidden";   // hidden | desktop（渲染失败后的兜底模式）
            public IntPtr DesktopHwnd;
            public uint DesktopPid;
            public bool UseBitBlt;
        }

        private static int ServeCmd()
        {
            try { Console.InputEncoding = Encoding.UTF8; Console.OutputEncoding = Encoding.UTF8; } catch { }
            JavaScriptSerializer ser = new JavaScriptSerializer();
            ser.MaxJsonLength = 128 * 1024 * 1024;
            ServeState st = new ServeState();
            string line;
            while ((line = Console.ReadLine()) != null)
            {
                if (line.Trim().Length == 0) continue;
                Dictionary<string, object> req = null;
                try { req = ser.Deserialize<Dictionary<string, object>>(line); } catch { }
                if (req == null)
                {
                    Console.WriteLine(ser.Serialize(ServeErr("bad json")));
                    Console.Out.Flush();
                    continue;
                }
                string cmd = req.ContainsKey("cmd") ? Convert.ToString(req["cmd"]).ToLowerInvariant() : "";
                object res;
                try { res = ServeHandle(st, cmd, req); }
                catch (Exception ex) { res = ServeErr(ex.Message); }
                Console.WriteLine(ser.Serialize(res));
                Console.Out.Flush();
            }
            ServeCleanup(st);
            return 0;
        }

        private static Dictionary<string, object> OK()
        {
            Dictionary<string, object> o = new Dictionary<string, object>();
            o["ok"] = true;
            return o;
        }

        private static Dictionary<string, object> ServeErr(string m)
        {
            Dictionary<string, object> o = new Dictionary<string, object>();
            o["ok"] = false;
            o["error"] = m;
            return o;
        }

        private static string S(Dictionary<string, object> req, string k, string def)
        {
            if (req == null || !req.ContainsKey(k) || req[k] == null) return def;
            return Convert.ToString(req[k]);
        }

        private static int I(Dictionary<string, object> req, string k, int def)
        {
            int v;
            if (req != null && req.ContainsKey(k) && int.TryParse(Convert.ToString(req[k]), out v)) return v;
            return def;
        }

        private static object ServeHandle(ServeState st, string cmd, Dictionary<string, object> req)
        {
            switch (cmd)
            {
                case "ping": return OK();
                case "start": return ServeStart(st, req);
                case "windows": return ServeWindows(st);
                case "shot": return ServeShot(st);
                case "click": return ServeClick(st, req);
                case "dblclick": return ServeDoubleClick(st, req);
                case "type": return ServeType(st, req);
                case "key": return ServeKey(st, req);
                case "stop": ServeCleanup(st); return OK();
                case "store_open": return ServeStoreOpen(st, req);
                case "store_invoke": return ServeStoreInvoke(st, req);
                case "store_state": return ServeStoreState(st, req);
                case "store_shot": return ServeStoreShot(st);
                case "store_dump": return ServeStoreDump(st, req);
                case "show": return ServeShow(st);
                case "hide": return ServeHide(st);
                case "store_show": return ServeStoreShow(st);
                case "store_hide": return ServeStoreHide(st);
                case "uia_dump": return ServeUiaDump(st, req);
                case "uia_invoke": return ServeUiaInvoke(st, req);
                case "uia_menu": return ServeUiaMenu(st, req);
                case "file_dialog": return ServeFileDialog(st, req);
                case "adopt": return ServeAdopt(st, req);
                case "restart_app": return ServeRestartApp(st, req);
                case "bring_front": return ServeBringFront(st);
                case "restart": return ServeRestart(st, req);
                case "fallback": return ServeFallback(st, req);
                case "store_close": return ServeStoreClose(st);
                default: return ServeErr("unknown cmd: " + cmd);
            }
        }

        private static List<object> ServeWindowList(IntPtr desk)
        {
            List<object> list = new List<object>();
            if (desk == IntPtr.Zero) return list;
            foreach (WinInfo w in EnumDesktopWindowsInfo(desk))
            {
                if (IsNoiseClass(w.ClassName)) continue;
                Dictionary<string, object> o = new Dictionary<string, object>();
                o["title"] = w.Title;
                o["class"] = w.ClassName;
                o["pid"] = (int)w.Pid;
                o["hwnd"] = "0x" + w.Handle.ToInt64().ToString("X");
                o["x"] = w.Rect.Left;
                o["y"] = w.Rect.Top;
                o["w"] = w.Width;
                o["h"] = w.Height;
                list.Add(o);
            }
            return list;
        }

        private static object ServeStart(ServeState st, Dictionary<string, object> req)
        {
            string exe = S(req, "exe", "notepad.exe");
            string args = S(req, "args", "");

            if (st.Desk == IntPtr.Zero)
            {
                st.DeskName = "aaim-hidden-" + Process.GetCurrentProcess().Id;
                st.Desk = Native.CreateDesktop(st.DeskName, IntPtr.Zero, IntPtr.Zero, 0, Native.GENERIC_ALL, IntPtr.Zero);
                if (st.Desk == IntPtr.Zero) throw new Win32Exception(Marshal.GetLastWin32Error(), "CreateDesktop failed");
            }
            if (st.Target != null) { try { if (!st.Target.HasExited) st.Target.Kill(); } catch { } }
            KillDesktopProcesses(st.Desk);
            Thread.Sleep(200);

            string realExe, realArgs;
            ResolveApp(exe, out realExe, out realArgs);
            if (!string.IsNullOrEmpty(args)) realArgs = args;

            HashSet<long> before = SnapshotDesktop(st.Desk);
            st.Target = LaunchOnDesktop(st.DeskName, realExe, realArgs);
            st.Pid = (uint)st.Target.Id;
            st.LastExe = realExe;
            st.LastArgs = realArgs;
            st.Mode = "hidden";
            st.DesktopHwnd = IntPtr.Zero;
            st.DesktopPid = 0;
            st.UseBitBlt = false;
            string note;
            st.LastHwnd = WaitForTopWindow(st.Desk, st.Pid, 8000, out note, before, HintFromArgs(realArgs));

            // 先存一帧基线，后续 click/type 的 diff 才有意义
            if (st.LastHwnd != IntPtr.Zero)
            {
                WaitStableRect(st.LastHwnd, 4000);
                Shot s0 = CapturePrintWindow(st.Desk, 1280, 800);
                if (st.Last != null) st.Last.Dispose();
                st.Last = (Bitmap)s0.Image.Clone();
                st.OffX = s0.OffsetX;
                st.OffY = s0.OffsetY;
                s0.Image.Dispose();
            }

            Dictionary<string, object> o = OK();
            o["pid"] = (int)st.Pid;
            o["windows"] = ServeWindowList(st.Desk);
            if (st.LastHwnd == IntPtr.Zero && note != null) o["error"] = note;
            return o;
        }

        private static object ServeWindows(ServeState st)
        {
            if (st.Desk == IntPtr.Zero && !(st.Mode == "desktop" && st.DesktopHwnd != IntPtr.Zero))
                throw new Exception("hidden desktop not started");
            Dictionary<string, object> o = OK();
            // 桌面兜底模式下列的是用户桌面的窗口，否则会误以为“没有窗口”
            o["windows"] = st.Mode == "desktop" ? ServeDefaultWindowList() : ServeWindowList(st.Desk);
            o["mode"] = st.Mode;
            return o;
        }

        private static List<object> ServeDefaultWindowList()
        {
            List<object> list = new List<object>();
            foreach (WinInfo w in EnumDefaultWindowsInfo())
            {
                if (IsNoiseClass(w.ClassName)) continue;
                if (w.Width < 80 || w.Height < 40) continue;
                Dictionary<string, object> o = new Dictionary<string, object>();
                o["title"] = w.Title;
                o["class"] = w.ClassName;
                o["pid"] = (int)w.Pid;
                o["hwnd"] = "0x" + w.Handle.ToInt64().ToString("X");
                o["x"] = w.Rect.Left; o["y"] = w.Rect.Top; o["w"] = w.Width; o["h"] = w.Height;
                o["visible"] = Native.IsWindowVisible(w.Handle);
                list.Add(o);
            }
            return list;
        }

        private static object ServeShot(ServeState st)
        {
            if (st.Desk == IntPtr.Zero && !(st.Mode == "desktop" && st.DesktopHwnd != IntPtr.Zero))
                throw new Exception("hidden desktop not started");
            Shot s;
            bool desktopMode = st.Mode == "desktop" && st.DesktopHwnd != IntPtr.Zero;
            if (desktopMode)
            {
                Bitmap bmp = CaptureWindowBitmap(st.DesktopHwnd);
                s = new Shot();
                s.Image = bmp;
                s.Windows = 1;
                s.NonBlack = NonBlackPercent(bmp);
                s.OffsetX = 0;
                s.OffsetY = 0;
            }
            else
            {
                s = st.UseBitBlt ? CaptureBitBlt(st.Desk, 1280, 800) : CapturePrintWindow(st.Desk, 1280, 800);
            }
            s.Blank = s.Windows > 0 && s.NonBlack < 1;
            int w = s.Image.Width, h = s.Image.Height;
            byte[] png;
            using (MemoryStream ms = new MemoryStream()) { s.Image.Save(ms, ImageFormat.Png); png = ms.ToArray(); }
            if (st.Last != null) st.Last.Dispose();
            st.Last = (Bitmap)s.Image.Clone();
            st.OffX = s.OffsetX;
            st.OffY = s.OffsetY;
            s.Image.Dispose();

            Dictionary<string, object> o = OK();
            o["png"] = Convert.ToBase64String(png);
            o["width"] = w;
            o["height"] = h;
            o["offsetX"] = st.OffX;
            o["offsetY"] = st.OffY;
            o["blank"] = s.Blank;
            o["method"] = desktopMode ? "desktop-window" : (st.UseBitBlt ? "bitblt" : "printwindow");
            o["mode"] = st.Mode;
            o["windows"] = ServeWindowList(st.Desk);
            return o;
        }

        private static IntPtr TopWindowOf(ServeState st)
        {
            if (st.LastHwnd != IntPtr.Zero) return st.LastHwnd;
            IntPtr best = IntPtr.Zero;
            long bestScore = -1;
            foreach (WinInfo w in EnumDesktopWindowsInfo(st.Desk))
            {
                if (IsNoiseClass(w.ClassName)) continue;
                long score = (long)w.Width * w.Height;
                if (score > bestScore) { bestScore = score; best = w.Handle; }
            }
            return best;
        }

        private static IntPtr WindowAtPoint(IntPtr desk, int x, int y)
        {
            IntPtr found = IntPtr.Zero;
            Native.EnumDesktopWindows(desk, delegate(IntPtr h, IntPtr l)
            {
                if (!Native.IsWindowVisible(h)) return true;
                Native.RECT r;
                if (!Native.GetWindowRect(h, out r)) return true;
                if (x < r.Left || x >= r.Right || y < r.Top || y >= r.Bottom) return true;
                StringBuilder cls = new StringBuilder(256);
                Native.GetClassName(h, cls, 256);
                if (IsNoiseClass(cls.ToString())) return true;
                found = h;
                return false;
            }, IntPtr.Zero);
            return found;
        }

        private static double CaptureAndDiff(ServeState st, IntPtr target, out string text)
        {
            text = "";
            Shot s;
            if (st.Mode == "desktop" && st.DesktopHwnd != IntPtr.Zero)
            {
                Bitmap bmp = CaptureWindowBitmap(st.DesktopHwnd);
                s = new Shot();
                s.Image = bmp;
                s.Windows = 1;
                s.OffsetX = 0;
                s.OffsetY = 0;
            }
            else
            {
                s = st.UseBitBlt ? CaptureBitBlt(st.Desk, 1280, 800) : CapturePrintWindow(st.Desk, 1280, 800);
            }
            double d = 0;
            if (st.Last != null)
            {
                DiffResult r = DiffBitmaps(st.Last, s.Image, null);
                d = r.DiffPercent / 100.0;
            }
            if (st.Last != null) st.Last.Dispose();
            st.Last = (Bitmap)s.Image.Clone();
            st.OffX = s.OffsetX;
            st.OffY = s.OffsetY;
            s.Image.Dispose();

            if (target != IntPtr.Zero)
            {
                IntPtr edit = FindEditChild(target);
                if (edit != IntPtr.Zero) text = ReadText(edit);
            }
            return d;
        }

        private static IntPtr DeepestChildAt(IntPtr parent, int screenX, int screenY)
        {
            IntPtr best = IntPtr.Zero;
            Native.EnumChildWindows(parent, delegate(IntPtr h, IntPtr l)
            {
                Native.RECT r;
                if (!Native.GetWindowRect(h, out r)) return true;
                if (screenX < r.Left || screenX >= r.Right || screenY < r.Top || screenY >= r.Bottom) return true;
                best = h;   // 递归枚举，最后命中的就是最深的那个
                return true;
            }, IntPtr.Zero);
            return best;
        }

        private static object ServeClick(ServeState st, Dictionary<string, object> req)
        {
            if (st.Desk == IntPtr.Zero && !(st.Mode == "desktop" && st.DesktopHwnd != IntPtr.Zero))
                throw new Exception("hidden desktop not started");
            int ix = I(req, "x", 0), iy = I(req, "y", 0);

            IntPtr h;
            IntPtr postTo;
            int cx, cy;
            int screenX, screenY;
            if (st.Mode == "desktop" && st.DesktopHwnd != IntPtr.Zero)
            {
                // 兜底模式：截图就是窗口图像，坐标换算成屏幕坐标
                h = st.DesktopHwnd;
                Native.RECT wr;
                Native.GetWindowRect(h, out wr);
                screenX = wr.Left + ix;
                screenY = wr.Top + iy;
                postTo = DeepestChildAt(h, screenX, screenY);
                if (postTo == IntPtr.Zero) postTo = h;
            }
            else
            {
                screenX = ix + st.OffX;
                screenY = iy + st.OffY;
                h = WindowAtPoint(st.Desk, screenX, screenY);
                if (h == IntPtr.Zero) h = TopWindowOf(st);
                if (h == IntPtr.Zero) throw new Exception("no window to click");
                // Chromium/Electron 的点击要发给坐标处最深的子窗口（渲染窗口），否则只有 hover
                postTo = DeepestChildAt(h, screenX, screenY);
                if (postTo == IntPtr.Zero) postTo = h;
            }

            Native.RECT pr;
            Native.GetWindowRect(postTo, out pr);
            cx = screenX - pr.Left;
            cy = screenY - pr.Top;

            IntPtr lp = (IntPtr)((cy << 16) | (cx & 0xFFFF));
            Native.PostMessage(postTo, Native.WM_MOUSEMOVE, IntPtr.Zero, lp);
            Native.PostMessage(postTo, Native.WM_LBUTTONDOWN, (IntPtr)1, lp);
            Native.PostMessage(postTo, Native.WM_LBUTTONUP, IntPtr.Zero, lp);
            Thread.Sleep(250);

            string text;
            double diff = CaptureAndDiff(st, h, out text);
            st.LastHwnd = h;

            Dictionary<string, object> o = OK();
            o["diff"] = diff;
            o["text"] = text;
            o["hwnd"] = "0x" + h.ToInt64().ToString("X");
            return o;
        }

        private static object ServeDoubleClick(ServeState st, Dictionary<string, object> req)
        {
            if (st.Desk == IntPtr.Zero && !(st.Mode == "desktop" && st.DesktopHwnd != IntPtr.Zero))
                throw new Exception("hidden desktop not started");
            int ix = I(req, "x", 0), iy = I(req, "y", 0);

            IntPtr h, postTo;
            int screenX, screenY;
            if (st.Mode == "desktop" && st.DesktopHwnd != IntPtr.Zero)
            {
                h = st.DesktopHwnd;
                Native.RECT wr;
                Native.GetWindowRect(h, out wr);
                screenX = wr.Left + ix;
                screenY = wr.Top + iy;
                postTo = DeepestChildAt(h, screenX, screenY);
                if (postTo == IntPtr.Zero) postTo = h;
            }
            else
            {
                screenX = ix + st.OffX;
                screenY = iy + st.OffY;
                h = WindowAtPoint(st.Desk, screenX, screenY);
                if (h == IntPtr.Zero) h = TopWindowOf(st);
                if (h == IntPtr.Zero) throw new Exception("no window to click");
                postTo = DeepestChildAt(h, screenX, screenY);
                if (postTo == IntPtr.Zero) postTo = h;
            }

            Native.RECT pr;
            Native.GetWindowRect(postTo, out pr);
            int cx = screenX - pr.Left;
            int cy = screenY - pr.Top;
            IntPtr lp = (IntPtr)((cy << 16) | (cx & 0xFFFF));

            Native.PostMessage(postTo, Native.WM_MOUSEMOVE, IntPtr.Zero, lp);
            Native.PostMessage(postTo, Native.WM_LBUTTONDOWN, (IntPtr)1, lp);
            Native.PostMessage(postTo, Native.WM_LBUTTONUP, IntPtr.Zero, lp);
            Thread.Sleep(60);
            Native.PostMessage(postTo, Native.WM_LBUTTONDBLCLK, (IntPtr)1, lp);
            Native.PostMessage(postTo, Native.WM_LBUTTONUP, IntPtr.Zero, lp);
            Thread.Sleep(250);

            string text;
            double diff = CaptureAndDiff(st, h, out text);
            st.LastHwnd = h;

            Dictionary<string, object> o = OK();
            o["diff"] = diff;
            o["text"] = text;
            o["hwnd"] = "0x" + h.ToInt64().ToString("X");
            return o;
        }

        private static object ServeType(ServeState st, Dictionary<string, object> req)
        {
            if (st.Desk == IntPtr.Zero && !(st.Mode == "desktop" && st.DesktopHwnd != IntPtr.Zero))
                throw new Exception("hidden desktop not started");
            string text = S(req, "text", "");
            IntPtr h = (st.Mode == "desktop" && st.DesktopHwnd != IntPtr.Zero) ? st.DesktopHwnd : TopWindowOf(st);
            if (h == IntPtr.Zero) throw new Exception("no window to type into");
            IntPtr edit = FindEditChild(h);
            IntPtr target = edit != IntPtr.Zero ? edit : h;
            foreach (char c in text)
            {
                Native.PostMessage(target, Native.WM_CHAR, (IntPtr)c, (IntPtr)1);
                Thread.Sleep(3);
            }
            Thread.Sleep(200);

            string got;
            double diff = CaptureAndDiff(st, h, out got);
            Dictionary<string, object> o = OK();
            o["diff"] = diff;
            o["text"] = got;
            return o;
        }

        private static uint VkOf(string key)
        {
            switch (key)
            {
                case "enter": case "return": return 0x0D;
                case "tab": return 0x09;
                case "esc": case "escape": return 0x1B;
                case "space": return 0x20;
                case "backspace": case "bs": return 0x08;
                case "delete": case "del": return 0x2E;
                case "up": return 0x26;
                case "down": return 0x28;
                case "left": return 0x25;
                case "right": return 0x27;
                case "home": return 0x24;
                case "end": return 0x23;
                case "pageup": return 0x21;
                case "pagedown": return 0x22;
            }
            if (key.Length == 1)
            {
                char c = char.ToUpperInvariant(key[0]);
                if (c >= 'A' && c <= 'Z') return c;
                if (c >= '0' && c <= '9') return c;
            }
            return 0;
        }

        private static object ServeKey(ServeState st, Dictionary<string, object> req)
        {
            if (st.Desk == IntPtr.Zero && !(st.Mode == "desktop" && st.DesktopHwnd != IntPtr.Zero))
                throw new Exception("hidden desktop not started");
            string combo = S(req, "combo", "").ToLowerInvariant().Replace(" ", "");
            if (combo.Length == 0) throw new Exception("missing combo");

            IntPtr h = (st.Mode == "desktop" && st.DesktopHwnd != IntPtr.Zero) ? st.DesktopHwnd : TopWindowOf(st);
            if (h == IntPtr.Zero) throw new Exception("no window");
            IntPtr edit = FindEditChild(h);
            IntPtr target = edit != IntPtr.Zero ? edit : h;

            string[] parts = combo.Split('+');
            string last = parts[parts.Length - 1];
            bool ctrl = Array.IndexOf(parts, "ctrl") >= 0 || Array.IndexOf(parts, "control") >= 0;

            string[] uiaNames = ctrl ? ShortcutNames(last) : null;
            string viaUia = null;
            if (uiaNames != null)
            {
                viaUia = TryInvokeByName(h, uiaNames);
                if (viaUia == null) viaUia = TryInvokeViaMenu(st, h, uiaNames);
            }
            if (viaUia != null)
            {
                Thread.Sleep(600);
                string gotU;
                double diffU = CaptureAndDiff(st, h, out gotU);
                Dictionary<string, object> ou = OK();
                ou["diff"] = diffU;
                ou["text"] = gotU;
                ou["method"] = "uia";
                ou["invoked"] = viaUia;
                return ou;
            }

            if (ctrl && last == "a") Native.PostMessage(target, Native.EM_SETSEL, (IntPtr)0, (IntPtr)(-1));
            else if (ctrl && last == "c") Native.PostMessage(target, Native.WM_COPY, IntPtr.Zero, IntPtr.Zero);
            else if (ctrl && last == "v") Native.PostMessage(target, Native.WM_PASTE, IntPtr.Zero, IntPtr.Zero);
            else
            {
                uint vk = VkOf(last);
                if (vk == 0) throw new Exception("unsupported key: " + combo);
                Native.PostMessage(target, Native.WM_KEYDOWN, (IntPtr)vk, (IntPtr)1);
                Native.PostMessage(target, Native.WM_KEYUP, (IntPtr)vk, (IntPtr)1);
            }
            Thread.Sleep(250);

            string got;
            double diff = CaptureAndDiff(st, h, out got);
            Dictionary<string, object> o = OK();
            o["diff"] = diff;
            o["text"] = got;
            o["method"] = "postmessage";
            return o;
        }

        // WinUI3 应用的快捷键走消息循环，PostMessage 的 WM_KEYDOWN 不带 Ctrl 状态 → 不生效。
        // 这些组合键改用 UIAutomation 直接触发对应按钮（Save/Open/...）。
        private static string[] ShortcutNames(string key)
        {
            switch (key)
            {
                case "s": return new string[] { "Save", "保存" };
                case "o": return new string[] { "Open", "打开" };
                case "n": return new string[] { "New", "新建" };
                case "p": return new string[] { "Print", "打印" };
                case "f": return new string[] { "Find", "查找" };
                case "h": return new string[] { "Replace", "替换" };
            }
            return null;
        }

        private static bool InvokeNoValue(AutomationElement el)
        {
            object pat;
            if (el.TryGetCurrentPattern(InvokePattern.Pattern, out pat)) { ((InvokePattern)pat).Invoke(); return true; }
            if (el.TryGetCurrentPattern(TogglePattern.Pattern, out pat)) { ((TogglePattern)pat).Toggle(); return true; }
            if (el.TryGetCurrentPattern(SelectionItemPattern.Pattern, out pat)) { ((SelectionItemPattern)pat).Select(); return true; }
            if (el.TryGetCurrentPattern(ExpandCollapsePattern.Pattern, out pat)) { ((ExpandCollapsePattern)pat).Expand(); return true; }
            return false;
        }

        private static string TryInvokeByName(IntPtr hwnd, string[] names)
        {
            try
            {
                AutomationElement root = AutomationElement.FromHandle(hwnd);
                if (root == null) return null;
                foreach (string n in names)
                {
                    Condition c = new PropertyCondition(AutomationElement.NameProperty, n);
                    AutomationElement el = root.FindFirst(TreeScope.Descendants, c);
                    if (el == null) continue;
                    if (InvokeNoValue(el)) return el.Current.Name;
                }
            }
            catch { }
            return null;
        }

        // WinUI3 的菜单项在独立弹出窗口里：先展开 File/文件 菜单，再在所有窗口里找目标项。
        private static string TryInvokeViaMenu(ServeState st, IntPtr hwnd, string[] names)
        {
            try
            {
                AutomationElement root = AutomationElement.FromHandle(hwnd);
                if (root == null) return null;
                string[] menus = new string[] { "File", "文件" };
                foreach (string m in menus)
                {
                    Condition mc = new PropertyCondition(AutomationElement.NameProperty, m);
                    AutomationElement menu = root.FindFirst(TreeScope.Descendants, mc);
                    if (menu == null) continue;
                    object pat;
                    if (!menu.TryGetCurrentPattern(ExpandCollapsePattern.Pattern, out pat)) continue;
                    ((ExpandCollapsePattern)pat).Expand();
                    Thread.Sleep(400);
                    string hit = InvokeInDesktopWindows(st.Desk, names);
                    if (hit != null) return hit;
                    try { ((ExpandCollapsePattern)pat).Collapse(); } catch { }
                }
            }
            catch { }
            return null;
        }

        private static string InvokeInDesktopWindows(IntPtr desk, string[] names)
        {
            if (desk == IntPtr.Zero) return null;
            int tried = 0;
            foreach (WinInfo w in EnumDesktopWindowsInfo(desk))
            {
                if (++tried > 12) break;
                try
                {
                    AutomationElement r = AutomationElement.FromHandle(w.Handle);
                    if (r == null) continue;
                    foreach (string n in names)
                    {
                        Condition c = new PropertyCondition(AutomationElement.NameProperty, n);
                        AutomationElement el = r.FindFirst(TreeScope.Descendants, c);
                        if (el != null && InvokeNoValue(el)) return el.Current.Name;
                    }
                }
                catch { }
            }
            return null;
        }

        private static AutomationElement FindInDesktopWindows(IntPtr desk, Condition cond)
        {
            if (desk == IntPtr.Zero) return null;
            int tried = 0;
            foreach (WinInfo w in EnumDesktopWindowsInfo(desk))
            {
                if (++tried > 12) break;
                try
                {
                    AutomationElement r = AutomationElement.FromHandle(w.Handle);
                    if (r == null) continue;
                    AutomationElement el = r.FindFirst(TreeScope.Descendants, cond);
                    if (el != null) return el;
                }
                catch { }
            }
            return null;
        }

        private static IntPtr ResolveServeWindow(ServeState st, Dictionary<string, object> req)
        {
            string hs = S(req, "hwnd", "");
            if (hs.Length > 0)
            {
                hs = hs.Replace("0x", "").Replace("0X", "");
                try { return new IntPtr(Convert.ToInt64(hs, 16)); } catch { }
            }
            return TopWindowOf(st);
        }

        private static object ServeUiaMenu(ServeState st, Dictionary<string, object> req)
        {
            string name = S(req, "name", "");
            if (name.Length == 0) throw new Exception("missing menu name");

            IntPtr h = ResolveServeWindow(st, req);
            if (h == IntPtr.Zero) throw new Exception("no window");
            AutomationElement root = AutomationElement.FromHandle(h);
            if (root == null) throw new Exception("UIA root not available");

            Condition c = new PropertyCondition(AutomationElement.NameProperty, name);
            AutomationElement menu = root.FindFirst(TreeScope.Descendants, c);
            if (menu == null) throw new Exception("menu not found: " + name);

            object pat;
            if (!menu.TryGetCurrentPattern(ExpandCollapsePattern.Pattern, out pat))
                throw new Exception("element has no ExpandCollapse: " + name);
            ((ExpandCollapsePattern)pat).Expand();
            Thread.Sleep(450);

            List<string> items = new List<string>();
            int tried = 0;
            foreach (WinInfo w in EnumDesktopWindowsInfo(st.Desk))
            {
                if (++tried > 12) break;
                try
                {
                    AutomationElement r = AutomationElement.FromHandle(w.Handle);
                    if (r != null) CollectMenuItems(r, 0, 3, items);
                }
                catch { }
            }

            Dictionary<string, object> o = OK();
            o["menu"] = name;
            o["items"] = items;
            return o;
        }

        private static void CollectMenuItems(AutomationElement el, int depth, int maxDepth, List<string> items)
        {
            if (depth > maxDepth || items.Count > 80) return;
            AutomationElementCollection kids = el.FindAll(TreeScope.Children, Condition.TrueCondition);
            foreach (AutomationElement k in kids)
            {
                string type = k.Current.ControlType.ProgrammaticName.Replace("ControlType.", "");
                string n = k.Current.Name ?? "";
                string id = k.Current.AutomationId ?? "";
                if (n.Length > 0 && (type == "MenuItem" || type == "ListItem"))
                {
                    string line = type + " \"" + n + "\"" + (id.Length > 0 ? " id=" + id : "");
                    if (!items.Contains(line)) items.Add(line);
                }
                CollectMenuItems(k, depth + 1, maxDepth, items);
            }
        }

        /// <summary>判断窗口是否属于 Qt 应用（类名 Qt5xx/Qt6xx，或进程加载了 Qt5Core/Qt6Core）。</summary>
        private static bool IsQtWindow(IntPtr hwnd)
        {
            try
            {
                StringBuilder cls = new StringBuilder(256);
                Native.GetClassName(hwnd, cls, 256);
                string c = cls.ToString();
                if (c.IndexOf("Qt5", StringComparison.OrdinalIgnoreCase) >= 0 ||
                    c.IndexOf("Qt6", StringComparison.OrdinalIgnoreCase) >= 0) return true;

                uint pid;
                Native.GetWindowThreadProcessId(hwnd, out pid);
                if (pid == 0) return false;

                IntPtr h = Native.OpenProcess(0x0410, false, pid);   // QUERY_INFORMATION | VM_READ
                if (h == IntPtr.Zero) return false;
                try
                {
                    IntPtr[] mods = new IntPtr[512];
                    uint need;
                    if (!Native.EnumProcessModules(h, mods, (uint)(mods.Length * IntPtr.Size), out need)) return false;
                    int count = (int)(need / (uint)IntPtr.Size);
                    if (count > mods.Length) count = mods.Length;
                    StringBuilder nm = new StringBuilder(260);
                    for (int i = 0; i < count; i++)
                    {
                        if (Native.GetModuleBaseName(h, mods[i], nm, 260) == 0) continue;
                        string n = nm.ToString().ToLowerInvariant();
                        if (n.StartsWith("qt5") || n.StartsWith("qt6")) return true;
                    }
                }
                finally { Native.CloseHandle(h); }
            }
            catch { }
            return false;
        }

        /// <summary>接管用户桌面上已在运行的窗口（单实例应用）：压到最底层、不抢焦点。</summary>
        private static object ServeAdopt(ServeState st, Dictionary<string, object> req)
        {
            IntPtr h = IntPtr.Zero;
            string wantHwnd = S(req, "hwnd", null);
            if (!string.IsNullOrEmpty(wantHwnd))
            {
                long v;
                if (wantHwnd.StartsWith("0x", StringComparison.OrdinalIgnoreCase))
                    long.TryParse(wantHwnd.Substring(2), System.Globalization.NumberStyles.HexNumber, null, out v);
                else long.TryParse(wantHwnd, out v);
                if (v != 0) h = (IntPtr)v;
            }

            string exe = S(req, "exe", null);
            string title = S(req, "title", null);
            if (h == IntPtr.Zero)
                h = FindDefaultWindow(exe, title);

            if (h == IntPtr.Zero)
                throw new Exception("用户桌面上没找到匹配窗口（exe/title）");

            uint pid;
            Native.GetWindowThreadProcessId(h, out pid);
            IntPtr fgBefore = Native.GetForegroundWindow();

            Native.SetWindowPos(h, (IntPtr)1 /* HWND_BOTTOM */, 0, 0, 0, 0,
                Native.SWP_NOSIZE | Native.SWP_NOACTIVATE);

            Thread.Sleep(250);
            IntPtr fgAfter = Native.GetForegroundWindow();
            bool focusKept = fgBefore == fgAfter;
            if (!focusKept && fgBefore != IntPtr.Zero)
            {
                // 前台被系统换掉了：尝试还原到原来的窗口（不激活目标窗口）
                try { Native.SetForegroundWindow(fgBefore); } catch { }
                Thread.Sleep(150);
                focusKept = Native.GetForegroundWindow() == fgBefore;
            }

            st.Mode = "desktop";
            st.DesktopHwnd = h;
            st.DesktopPid = pid;
            st.UseBitBlt = false;

            Dictionary<string, object> o = OK();
            o["hwnd"] = "0x" + h.ToInt64().ToString("X");
            o["title"] = WindowTextOf(h);
            o["pid"] = (int)pid;
            o["focusKept"] = focusKept;
            o["windows"] = ServeWindowList(st.Desk);
            return o;
        }

        /// <summary>彻底重启一个已经在运行的应用（清掉托盘/挂死实例），在用户桌面底层起来，不抢焦点。</summary>
        private static object ServeRestartApp(ServeState st, Dictionary<string, object> req)
        {
            string exe = S(req, "exe", null);
            if (string.IsNullOrEmpty(exe)) throw new Exception("missing exe");
            string args = S(req, "args", "");
            string name = Path.GetFileNameWithoutExtension(exe);

            int killed = 0;
            foreach (Process p in Process.GetProcessesByName(name))
            {
                try { p.Kill(); killed++; } catch { }
            }
            // 等进程真正退出，避免单实例又转给旧实例
            Stopwatch sw = Stopwatch.StartNew();
            while (sw.ElapsedMilliseconds < 6000 && Process.GetProcessesByName(name).Length > 0)
                Thread.Sleep(200);

            IntPtr fgBefore = Native.GetForegroundWindow();
            HashSet<long> before = SnapshotDefaultWindows();
            Process proc = LaunchOnDefaultDesktop(exe, args);
            IntPtr h = WaitForNewWindowOnDefault((uint)proc.Id, before, 15000);
            if (h == IntPtr.Zero) h = FindDefaultWindow(exe, null);
            if (h == IntPtr.Zero) throw new Exception("重启后没有找到窗口");

            Native.SetWindowPos(h, (IntPtr)1, 0, 0, 0, 0, Native.SWP_NOSIZE | Native.SWP_NOACTIVATE);
            Thread.Sleep(400);
            bool focusKept = Native.GetForegroundWindow() == fgBefore;
            if (!focusKept && fgBefore != IntPtr.Zero)
            {
                try { Native.SetForegroundWindow(fgBefore); } catch { }
                Thread.Sleep(150);
                focusKept = Native.GetForegroundWindow() == fgBefore;
            }

            uint pid;
            Native.GetWindowThreadProcessId(h, out pid);
            st.Mode = "desktop";
            st.DesktopHwnd = h;
            st.DesktopPid = pid;
            st.UseBitBlt = false;

            Dictionary<string, object> o = OK();
            o["hwnd"] = "0x" + h.ToInt64().ToString("X");
            o["title"] = WindowTextOf(h);
            o["pid"] = (int)pid;
            o["killed"] = killed;
            o["focusKept"] = focusKept;
            o["windows"] = ServeDefaultWindowList();
            return o;
        }

        /// <summary>最后手段：把接管的窗口提到前台（会抢焦点）。</summary>
        private static object ServeBringFront(ServeState st)
        {
            IntPtr h = st.DesktopHwnd;
            if (h == IntPtr.Zero)
            {
                if (st.Mode == "store" && st.StoreHwnd != IntPtr.Zero) h = st.StoreHwnd;
            }
            if (h == IntPtr.Zero) throw new Exception("没有接管的窗口：先 hiddenStart 或 hiddenAdopt");

            Native.ShowWindow(h, 9);   // SW_RESTORE
            Native.BringWindowToTop(h);

            // 前台锁绕过：临时把目标线程和当前前台线程挂在一起
            uint pid;
            uint tid = Native.GetWindowThreadProcessId(h, out pid);
            IntPtr fg = Native.GetForegroundWindow();
            uint fgTid = fg == IntPtr.Zero ? 0 : Native.GetWindowThreadProcessId(fg, out pid);
            bool attached = false;
            if (fgTid != 0 && tid != 0 && fgTid != tid)
                attached = Native.AttachThreadInput(fgTid, tid, true);
            try
            {
                Native.SetForegroundWindow(h);
                Thread.Sleep(200);
                if (Native.GetForegroundWindow() != h)
                {
                    Native.SwitchToThisWindow(h, false);
                    Thread.Sleep(200);
                }
            }
            finally
            {
                if (attached) Native.AttachThreadInput(fgTid, tid, false);
            }

            Dictionary<string, object> o = OK();
            o["hwnd"] = "0x" + h.ToInt64().ToString("X");
            o["title"] = WindowTextOf(h);
            o["foreground"] = Native.GetForegroundWindow() == h;
            return o;
        }

        private static IntPtr FindDefaultWindow(string exe, string title)
        {
            IntPtr best = IntPtr.Zero;
            long bestScore = long.MinValue;
            bool sawOnlyToolOrTiny = false;
            string exeName = string.IsNullOrEmpty(exe) ? null : Path.GetFileNameWithoutExtension(exe);
            foreach (WinInfo w in EnumDefaultWindowsInfo())
            {
                if (IsNoiseClass(w.ClassName)) continue;
                // 托盘里隐藏的窗口不要接管（强行 ShowWindow 会破坏 Electron 的渲染状态）
                if (!Native.IsWindowVisible(w.Handle)) continue;
                if (w.Width < 120 || w.Height < 60) continue;
                bool hit;
                if (!string.IsNullOrEmpty(title))
                    hit = (w.Title ?? "").IndexOf(title, StringComparison.OrdinalIgnoreCase) >= 0;
                else if (exeName != null)
                {
                    string pn = "";
                    try { pn = Process.GetProcessById((int)w.Pid).ProcessName; } catch { }
                    hit = pn.Equals(exeName, StringComparison.OrdinalIgnoreCase);
                }
                else hit = true;
                if (!hit) continue;

                long ex = 0;
                try { ex = Native.GetWindowLongPtr(w.Handle, Native.GWL_EXSTYLE).ToInt64(); } catch { }
                bool tool = (ex & Native.WS_EX_TOOLWINDOW) != 0;
                bool tiny = w.Width < 400 || w.Height < 300;   // 浮窗/拖拽条这类
                if (tool || tiny) { sawOnlyToolOrTiny = true; continue; }

                long score = (long)w.Width * w.Height;
                if (title != null && (w.Title ?? "").IndexOf(title, StringComparison.OrdinalIgnoreCase) >= 0) score += 1000000;
                if (score > bestScore) { bestScore = score; best = w.Handle; }
            }
            if (best == IntPtr.Zero && sawOnlyToolOrTiny)
                throw new Exception("只找到浮窗/工具窗口（主窗口可能在托盘里）。请先让用户把主窗口恢复出来，不要用 ShowWindow 强行显示——那会让 Electron 渲染失效");
            return best;
        }

        /// <summary>文件选择/保存对话框：标准 #32770 用 UIA 填路径，Qt 自绘对话框回退为字符注入 + 回车。</summary>
        private static object ServeFileDialog(ServeState st, Dictionary<string, object> req)
        {
            if (st.Desk == IntPtr.Zero && !(st.Mode == "desktop" && st.DesktopHwnd != IntPtr.Zero))
                throw new Exception("hidden desktop not started");
            string path = S(req, "path", null);
            if (string.IsNullOrEmpty(path)) throw new Exception("missing path");

            IntPtr dlg = FindFileDialog(st.Mode == "desktop" ? EnumDefaultWindowsInfo() : EnumDesktopWindowsInfo(st.Desk));
            if (dlg == IntPtr.Zero)
            {
                string selfDrawn = FindSelfDrawnDialog(st.Mode == "desktop" ? EnumDefaultWindowsInfo() : EnumDesktopWindowsInfo(st.Desk));
                if (selfDrawn != null)
                {
                    Dictionary<string, object> e = OK();
                    e["ok"] = false;
                    e["status"] = "self_drawn";
                    e["error"] = "文件对话框是应用自绘的（" + selfDrawn + "），没有标准文件名编辑框，UIA 也用不了";
                    e["hint"] = "用 hiddenShot 截图 → hiddenClick 单击列表项（单击即可，文件名框会自动填充）→ 再点「上传/打开」。不要再用 hiddenFileDialog。";
                    return e;
                }
                throw new Exception("没有找到文件选择对话框：先触发“上传/选择文件”，确认它在隐藏桌面里出现");
            }

            uint dialogPid;
            Native.GetWindowThreadProcessId(dlg, out dialogPid);

            bool qt = IsQtWindow(dlg);
            string dialogTitle = WindowTextOf(dlg);
            string method = "";
            string note = "";

            if (!qt)
            {
                AutomationElement root = AutomationElement.FromHandle(dlg);
                AutomationElement edit = FindFileNameEdit(root);
                if (edit != null)
                {
                    try
                    {
                        object vp;
                        if (edit.TryGetCurrentPattern(ValuePattern.Pattern, out vp))
                        {
                            ((ValuePattern)vp).SetValue(path);
                            method = "uia-value";
                        }
                    }
                    catch { }
                    if (method.Length == 0)
                    {
                        try
                        {
                            int hwnd = edit.Current.NativeWindowHandle;
                            if (hwnd != 0)
                            {
                                Native.SendMessage((IntPtr)hwnd, Native.WM_SETTEXT, IntPtr.Zero, path);
                                method = "wm_settext";
                            }
                        }
                        catch { }
                    }
                }
                if (method.Length == 0)
                {
                    IntPtr he = FindEditChild(dlg);
                    if (he != IntPtr.Zero)
                    {
                        Native.SendMessage(he, Native.WM_SETTEXT, IntPtr.Zero, path);
                        method = "wm_settext";
                    }
                }
            }

            if (method.Length == 0)
            {
                // Qt 自绘对话框没有可用的 UIA 编辑框：按字符注入，Qt 会转给当前焦点控件
                foreach (char c in path)
                {
                    Native.PostMessage(dlg, Native.WM_CHAR, (IntPtr)c, (IntPtr)1);
                    Thread.Sleep(3);
                }
                Thread.Sleep(250);
                method = "typed";
                note = "Qt 对话框不支持 UIA：已按字符写入。若路径没进输入框，先 hiddenClick 点一下文件名框再重试";
            }

            bool clicked = ClickDialogButton(dlg);
            Thread.Sleep(700);

            Dictionary<string, object> o = OK();
            o["window"] = dialogTitle;
            o["qt"] = qt;
            o["method"] = method;
            o["clicked"] = clicked;
            o["pid"] = (int)dialogPid;
            if (note.Length > 0) o["note"] = note;
            o["windows"] = ServeWindowList(st.Desk);
            return o;
        }

        private static string FindSelfDrawnDialog(IEnumerable<WinInfo> windows)
        {
            foreach (WinInfo w in windows)
            {
                if (IsNoiseClass(w.ClassName)) continue;
                string t = w.Title ?? "";
                string c = w.ClassName ?? "";
                if (c == "#32770") continue;
                if (c.IndexOf("Qt5", StringComparison.OrdinalIgnoreCase) >= 0 ||
                    c.IndexOf("Qt6", StringComparison.OrdinalIgnoreCase) >= 0) continue;
                bool titleHit =
                    t.IndexOf("打开", StringComparison.Ordinal) >= 0 ||
                    t.IndexOf("选择文件", StringComparison.Ordinal) >= 0 ||
                    t.IndexOf("上传", StringComparison.Ordinal) >= 0 ||
                    t.IndexOf("Open", StringComparison.OrdinalIgnoreCase) >= 0 ||
                    t.IndexOf("Select", StringComparison.OrdinalIgnoreCase) >= 0;
                if (titleHit) return t + " / " + c;
            }
            return null;
        }

        private static IntPtr FindFileDialog(IEnumerable<WinInfo> windows)
        {
            foreach (WinInfo w in windows)
            {
                if (IsNoiseClass(w.ClassName)) continue;
                string t = w.Title ?? "";
                string c = w.ClassName ?? "";
                bool titleHit =
                    t.IndexOf("打开", StringComparison.Ordinal) >= 0 ||
                    t.IndexOf("选择", StringComparison.Ordinal) >= 0 ||
                    t.IndexOf("另存为", StringComparison.Ordinal) >= 0 ||
                    t.IndexOf("Open", StringComparison.OrdinalIgnoreCase) >= 0 ||
                    t.IndexOf("Save", StringComparison.OrdinalIgnoreCase) >= 0 ||
                    t.IndexOf("Select", StringComparison.OrdinalIgnoreCase) >= 0;
                bool native = c == "#32770";
                bool qt = c.IndexOf("Qt5", StringComparison.OrdinalIgnoreCase) >= 0 ||
                          c.IndexOf("Qt6", StringComparison.OrdinalIgnoreCase) >= 0;
                if (native && (titleHit || FindEditChild(w.Handle) != IntPtr.Zero)) return w.Handle;
                if (qt && titleHit) return w.Handle;
            }
            return IntPtr.Zero;
        }

        private static AutomationElement FindFileNameEdit(AutomationElement root)
        {
            if (root == null) return null;
            try
            {
                AutomationElement byId = root.FindFirst(TreeScope.Descendants,
                    new PropertyCondition(AutomationElement.AutomationIdProperty, "1148"));
                if (byId != null) return byId;
            }
            catch { }
            try
            {
                AutomationElementCollection all = root.FindAll(TreeScope.Descendants,
                    new PropertyCondition(AutomationElement.ControlTypeProperty, ControlType.Edit));
                foreach (AutomationElement e in all)
                {
                    string n = e.Current.Name ?? "";
                    if (n.IndexOf("文件名", StringComparison.Ordinal) >= 0 ||
                        n.IndexOf("File name", StringComparison.OrdinalIgnoreCase) >= 0) return e;
                }
                return all.Count > 0 ? all[0] : null;
            }
            catch { return null; }
        }

        private static bool ClickDialogButton(IntPtr dlg)
        {
            try
            {
                AutomationElement root = AutomationElement.FromHandle(dlg);
                string[] names = { "打开(O)", "打开", "Open", "选择", "Select", "保存(S)", "保存", "Save", "确定", "OK" };
                foreach (string n in names)
                {
                    AutomationElement b = root.FindFirst(TreeScope.Descendants,
                        new PropertyCondition(AutomationElement.NameProperty, n));
                    if (b != null && InvokeNoValue(b)) return true;
                }
            }
            catch { }

            IntPtr btn = FindButtonByText(dlg, new string[] { "打开", "Open", "选择", "Select", "保存", "Save", "确定", "OK" });
            if (btn != IntPtr.Zero)
            {
                Native.PostMessage(btn, 0x00F5 /* BM_CLICK */, IntPtr.Zero, IntPtr.Zero);
                return true;
            }

            Native.PostMessage(dlg, Native.WM_KEYDOWN, (IntPtr)0x0D, (IntPtr)1);
            Native.PostMessage(dlg, Native.WM_KEYUP, (IntPtr)0x0D, (IntPtr)1);
            return false;
        }

        private static IntPtr FindButtonByText(IntPtr parent, string[] names)
        {
            IntPtr found = IntPtr.Zero;
            Native.EnumChildWindows(parent, delegate(IntPtr h, IntPtr l)
            {
                if (found != IntPtr.Zero) return false;
                string cls = ClassOf(h);
                if (cls == "Button")
                {
                    string t = WindowTextOf(h);
                    foreach (string n in names)
                    {
                        if (t == n || t.StartsWith(n, StringComparison.Ordinal)) { found = h; return false; }
                    }
                }
                return true;
            }, IntPtr.Zero);
            return found;
        }

        private static string WindowTextOf(IntPtr h)
        {
            StringBuilder sb = new StringBuilder(512);
            Native.GetWindowText(h, sb, 512);
            return sb.ToString();
        }

        private static string ClassOf(IntPtr h)
        {
            StringBuilder sb = new StringBuilder(256);
            Native.GetClassName(h, sb, 256);
            return sb.ToString();
        }
        private static object ServeUiaDump(ServeState st, Dictionary<string, object> req)
        {
            IntPtr h = ResolveServeWindow(st, req);
            if (h == IntPtr.Zero) throw new Exception("no window");
            AutomationElement root = AutomationElement.FromHandle(h);
            if (root == null) throw new Exception("UIA root not available");
            List<string> lines = new List<string>();
            DumpUiaLines(root, 0, I(req, "depth", 5), lines);
            bool qt = IsQtWindow(h);
            if (qt) lines.Insert(0, "[Qt 窗口] Qt 不实现 UIA Invoke，请直接用 hiddenClick / hiddenClickText");
            Dictionary<string, object> o = OK();
            o["tree"] = lines;
            o["qt"] = qt;
            o["hwnd"] = "0x" + h.ToInt64().ToString("X");
            return o;
        }

        private static object ServeUiaInvoke(ServeState st, Dictionary<string, object> req)
        {
            IntPtr h = ResolveServeWindow(st, req);
            if (h == IntPtr.Zero) throw new Exception("no window");

            // 硬拦截：Qt 客户端（QQ/微信等）不实现 InvokePattern，调用必然失败
            if (IsQtWindow(h))
            {
                Dictionary<string, object> e = OK();
                e["ok"] = false;
                e["status"] = "rejected";
                e["error"] = "Qt 应用不支持 UIAutomation Invoke";
                e["hint"] = "改用 hiddenClick(x,y) 坐标点击，或 hiddenClickText(\"文字\") 走 OCR";
                e["hwnd"] = "0x" + h.ToInt64().ToString("X");
                return e;
            }

            AutomationElement root = AutomationElement.FromHandle(h);
            if (root == null) throw new Exception("UIA root not available");

            string id = S(req, "automationId", null);
            string name = S(req, "name", null);
            if (id == null && name == null) throw new Exception("missing automationId or name");

            Condition cond = id != null
                ? (Condition)new PropertyCondition(AutomationElement.AutomationIdProperty, id)
                : new PropertyCondition(AutomationElement.NameProperty, name);
            AutomationElement el = root.FindFirst(TreeScope.Descendants, cond);
            // 菜单项在独立弹层窗口里，主窗口树里找不到时去桌面上所有窗口找
            if (el == null) el = FindInDesktopWindows(st.Desk, cond);
            if (el == null) throw new Exception("element not found: " + (id != null ? id : name));

            bool ok = InvokeNoValue(el);
            Thread.Sleep(500);
            string got;
            double diff = CaptureAndDiff(st, h, out got);

            Dictionary<string, object> o = OK();
            o["invoked"] = ok;
            o["name"] = el.Current.Name;
            o["diff"] = diff;
            o["text"] = got;
            return o;
        }

        // 从启动参数里取文件名，用来在“恢复多标签”的窗口里认出我们新开的那个
        private static string HintFromArgs(string args)
        {
            if (string.IsNullOrEmpty(args)) return null;
            string a = args.Trim();
            if (a.StartsWith("\""))
            {
                int e = a.IndexOf('"', 1);
                if (e > 1) a = a.Substring(1, e - 1);
            }
            else
            {
                int sp = a.IndexOf(' ');
                if (sp > 0) a = a.Substring(0, sp);
            }
            string name = Path.GetFileName(a);
            return string.IsNullOrEmpty(name) ? null : name;
        }

        // ---- 渲染失败的分级降级 ----

        private static bool IsChromiumLike(string exe)
        {
            string n = Path.GetFileNameWithoutExtension(exe ?? "").ToLowerInvariant();
            return n == "chrome" || n == "msedge" || n == "brave" || n == "vivaldi" || n == "opera" || n.Contains("electron");
        }

        private static HashSet<long> SnapshotDefaultWindows()
        {
            HashSet<long> set = new HashSet<long>();
            foreach (WinInfo w in EnumDefaultWindowsInfo()) set.Add(w.Handle.ToInt64());
            return set;
        }

        private static Process LaunchOnDefaultDesktop(string exe, string args)
        {
            Native.STARTUPINFO si = new Native.STARTUPINFO();
            si.cb = Marshal.SizeOf(typeof(Native.STARTUPINFO));
            si.dwFlags = Native.STARTF_USESHOWWINDOW;
            si.wShowWindow = (short)Native.SW_SHOW;

            StringBuilder cmdline = new StringBuilder("\"" + exe + "\"");
            if (!string.IsNullOrEmpty(args)) cmdline.Append(" ").Append(args);

            string workDir = Path.GetDirectoryName(exe);
            if (string.IsNullOrEmpty(workDir)) workDir = Environment.CurrentDirectory;

            Native.PROCESS_INFORMATION pi;
            bool ok = Native.CreateProcess(null, cmdline, IntPtr.Zero, IntPtr.Zero, false, 0, IntPtr.Zero, workDir, ref si, out pi);
            if (!ok) throw new Win32Exception(Marshal.GetLastWin32Error(), "CreateProcess(default desktop) failed");
            Native.CloseHandle(pi.hThread);
            Native.CloseHandle(pi.hProcess);
            return Process.GetProcessById((int)pi.dwProcessId);
        }

        private static IntPtr WaitForNewWindowOnDefault(uint pid, HashSet<long> before, int timeoutMs)
        {
            Stopwatch sw = Stopwatch.StartNew();
            while (sw.ElapsedMilliseconds < timeoutMs)
            {
                IntPtr best = IntPtr.Zero;
                long bestScore = -1;
                foreach (WinInfo w in EnumDefaultWindowsInfo())
                {
                    if (IsNoiseClass(w.ClassName)) continue;
                    if (w.Width < 120 || w.Height < 60) continue;
                    bool samePid = w.Pid == pid;
                    bool isNew = !before.Contains(w.Handle.ToInt64());
                    if (!samePid && !isNew) continue;
                    long score = (long)w.Width * w.Height + (samePid ? 200000000L : 0);
                    if (score > bestScore) { bestScore = score; best = w.Handle; }
                }
                if (best != IntPtr.Zero) return best;
                Thread.Sleep(250);
            }
            return IntPtr.Zero;
        }

        private static object ServeRestart(ServeState st, Dictionary<string, object> req)
        {
            if (st.LastExe.Length == 0) throw new Exception("no target to restart");
            bool gpuOff = S(req, "gpuOff", "1") != "0";
            string extra = (gpuOff && IsChromiumLike(st.LastExe)) ? " --disable-gpu --disable-gpu-compositing" : "";

            KillDesktopProcesses(st.Desk);
            Thread.Sleep(200);
            HashSet<long> before = SnapshotDesktop(st.Desk);
            st.Target = LaunchOnDesktop(st.DeskName, st.LastExe, st.LastArgs + extra);
            st.Pid = (uint)st.Target.Id;
            st.Mode = "hidden";
            st.DesktopHwnd = IntPtr.Zero;
            st.DesktopPid = 0;
            st.UseBitBlt = false;
            string note;
            st.LastHwnd = WaitForTopWindow(st.Desk, st.Pid, 10000, out note, before);

            Dictionary<string, object> o = OK();
            o["ok"] = st.LastHwnd != IntPtr.Zero;
            o["pid"] = (int)st.Pid;
            o["gpuFlags"] = extra.Trim();
            o["windows"] = ServeWindowList(st.Desk);
            return o;
        }

        private static object ServeFallback(ServeState st, Dictionary<string, object> req)
        {
            if (st.Desk == IntPtr.Zero && !(st.Mode == "desktop" && st.DesktopHwnd != IntPtr.Zero))
                throw new Exception("hidden desktop not started");
            if (st.LastExe.Length == 0) throw new Exception("no target");

            List<string> log = new List<string>();
            int force = I(req, "force", 0);   // 测试用：直接跳到某一级

            // 0) 当前方式
            Shot s0 = CapturePrintWindow(st.Desk, 1280, 800);
            int nb0 = s0.NonBlack;
            s0.Image.Dispose();
            log.Add("printwindow nonBlack=" + nb0 + "%");
            if (force <= 0 && nb0 >= 1) return FallbackResult(st, 0, "printwindow", false, log);

            // 1) 换 bitblt
            try
            {
                Shot s1 = CaptureBitBlt(st.Desk, 1280, 800);
                int nb1 = s1.Image != null ? NonBlackPercent(s1.Image) : 0;
                if (s1.Image != null) s1.Image.Dispose();
                log.Add("bitblt nonBlack=" + nb1 + "%");
                if (force <= 1 && nb1 >= 1)
                {
                    st.Mode = "hidden";
                    st.UseBitBlt = true;
                    return FallbackResult(st, 1, "bitblt", false, log);
                }
            }
            catch (Exception ex) { log.Add("bitblt failed: " + ex.Message); }

            // 2) 在隐藏桌面重启（Chromium 关 GPU）
            string extra = IsChromiumLike(st.LastExe) ? " --disable-gpu --disable-gpu-compositing" : "";
            try
            {
                KillDesktopProcesses(st.Desk);
                Thread.Sleep(200);
                HashSet<long> before = SnapshotDesktop(st.Desk);
                st.Target = LaunchOnDesktop(st.DeskName, st.LastExe, st.LastArgs + extra);
                st.Pid = (uint)st.Target.Id;
                st.Mode = "hidden";
                st.UseBitBlt = false;
                st.DesktopHwnd = IntPtr.Zero;
                string note;
                st.LastHwnd = WaitForTopWindow(st.Desk, st.Pid, 10000, out note, before);
                Shot s2 = CapturePrintWindow(st.Desk, 1280, 800);
                int nb2 = s2.NonBlack;
                s2.Image.Dispose();
                log.Add("restart hidden nonBlack=" + nb2 + "%" + (extra.Length > 0 ? " (gpu off)" : ""));
                if (force <= 2 && nb2 >= 1) return FallbackResult(st, 2, "printwindow", false, log);
            }
            catch (Exception ex) { log.Add("restart hidden failed: " + ex.Message); }

            // 3) 落到用户桌面：压到底层、不抢焦点
            try
            {
                KillDesktopProcesses(st.Desk);
                IntPtr fgBefore = Native.GetForegroundWindow();
                HashSet<long> before = SnapshotDefaultWindows();
                Process p3 = LaunchOnDefaultDesktop(st.LastExe, st.LastArgs + extra);
                IntPtr h3 = WaitForNewWindowOnDefault((uint)p3.Id, before, 12000);
                string adopted = "";
                if (h3 == IntPtr.Zero)
                {
                    // 单实例应用：新进程把请求转给已存在的实例后自己退出，桌面上不会有“新窗口”
                    h3 = FindDefaultWindow(st.LastExe, null);
                    if (h3 == IntPtr.Zero) throw new Exception("no window on user desktop");
                    adopted = "（单实例：接管已运行窗口）";
                }

                Native.SetWindowPos(h3, (IntPtr)1, 0, 0, 0, 0, Native.SWP_NOSIZE | Native.SWP_NOACTIVATE);
                Thread.Sleep(300);
                IntPtr fgAfter = Native.GetForegroundWindow();
                bool focusKept = fgBefore == fgAfter;
                if (!focusKept && fgBefore != IntPtr.Zero)
                {
                    try { Native.SetForegroundWindow(fgBefore); } catch { }
                    Thread.Sleep(150);
                    focusKept = Native.GetForegroundWindow() == fgBefore;
                }

                uint h3pid;
                Native.GetWindowThreadProcessId(h3, out h3pid);
                st.Mode = "desktop";
                st.DesktopHwnd = h3;
                st.DesktopPid = h3pid;
                st.UseBitBlt = false;

                Bitmap b3 = CaptureWindowBitmap(h3);
                int nb3 = NonBlackPercent(b3);
                b3.Dispose();
                log.Add("desktop bottom nonBlack=" + nb3 + "%, focusKept=" + focusKept + adopted);

                Dictionary<string, object> o = FallbackResult(st, 3, "desktop-window", nb3 < 1, log);
                o["focusKept"] = focusKept;
                return o;
            }
            catch (Exception ex)
            {
                log.Add("desktop fallback failed: " + ex.Message);
                Dictionary<string, object> o = OK();
                o["ok"] = false;
                o["level"] = 4;
                o["hint"] = "自动降级都失败；建议改用 store 兼容模式，或让用户手动打开程序";
                o["log"] = log;
                return o;
            }
        }

        private static Dictionary<string, object> FallbackResult(ServeState st, int level, string method, bool blank, List<string> log)
        {
            Dictionary<string, object> o = OK();
            o["ok"] = !blank;
            o["level"] = level;
            o["method"] = method;
            o["blank"] = blank;
            o["mode"] = st.Mode;
            o["log"] = log;
            return o;
        }

        // ---- 一键提到前台 / 隐藏 ----

        private static object ServeShow(ServeState st)
        {
            if (st.Desk == IntPtr.Zero && !(st.Mode == "desktop" && st.DesktopHwnd != IntPtr.Zero))
                throw new Exception("hidden desktop not started");
            if (st.InputDesk == IntPtr.Zero)
                st.InputDesk = Native.OpenInputDesktop(0, false, Native.DESKTOP_ALL_ACCESS);
            if (!Native.SwitchDesktop(st.Desk))
                throw new Win32Exception(Marshal.GetLastWin32Error(), "SwitchDesktop failed");
            Dictionary<string, object> o = OK();
            o["visible"] = true;
            return o;
        }

        private static object ServeHide(ServeState st)
        {
            if (st.InputDesk == IntPtr.Zero) throw new Exception("no previous desktop to switch back to");
            if (!Native.SwitchDesktop(st.InputDesk))
                throw new Win32Exception(Marshal.GetLastWin32Error(), "SwitchDesktop back failed");
            Dictionary<string, object> o = OK();
            o["visible"] = false;
            return o;
        }

        private static object ServeStoreShow(ServeState st)
        {
            if (st.StoreHwnd == IntPtr.Zero) throw new Exception("store app not open");
            Native.ShowWindow(st.StoreHwnd, Native.SW_SHOW);
            Native.SetWindowPos(st.StoreHwnd, IntPtr.Zero, 0, 0, 0, 0, Native.SWP_NOSIZE | Native.SWP_NOACTIVATE);
            Native.SetForegroundWindow(st.StoreHwnd);
            Dictionary<string, object> o = OK();
            o["visible"] = true;
            return o;
        }

        private static object ServeStoreHide(ServeState st)
        {
            if (st.StoreHwnd == IntPtr.Zero) throw new Exception("store app not open");
            Native.SetWindowPos(st.StoreHwnd, (IntPtr)1, 0, 0, 0, 0, Native.SWP_NOSIZE | Native.SWP_NOACTIVATE);
            Dictionary<string, object> o = OK();
            o["visible"] = false;
            return o;
        }

        private static void ServeCleanup(ServeState st)
        {
            if (st.Target != null) { try { if (!st.Target.HasExited) st.Target.Kill(); } catch { } st.Target = null; }
            // 兜底模式：关掉落到用户桌面的那个窗口/进程
            if (st.DesktopHwnd != IntPtr.Zero) { try { Native.PostMessage(st.DesktopHwnd, Native.WM_CLOSE, IntPtr.Zero, IntPtr.Zero); } catch { } }
            if (st.DesktopPid != 0) { try { Process.GetProcessById((int)st.DesktopPid).Kill(); } catch { } }
            st.DesktopHwnd = IntPtr.Zero;
            st.DesktopPid = 0;
            st.Mode = "hidden";
            st.UseBitBlt = false;
            KillDesktopProcesses(st.Desk);
            if (st.Last != null) { st.Last.Dispose(); st.Last = null; }
            if (st.StoreLast != null) { st.StoreLast.Dispose(); st.StoreLast = null; }
            if (st.Desk != IntPtr.Zero) { Native.CloseDesktop(st.Desk); st.Desk = IntPtr.Zero; }
            if (st.InputDesk != IntPtr.Zero) { Native.CloseDesktop(st.InputDesk); st.InputDesk = IntPtr.Zero; }
            st.LastHwnd = IntPtr.Zero;
        }

        // ---- Store 兼容（MSIX 无法进自定义桌面，用底层 z 序 + UIA） ----

        private static object ServeStoreOpen(ServeState st, Dictionary<string, object> req)
        {
            string aumid = S(req, "aumid", "");
            if (aumid.Length == 0) throw new Exception("missing aumid");

            HashSet<long> before = new HashSet<long>();
            foreach (WinInfo w in EnumDefaultWindowsInfo()) before.Add(w.Handle.ToInt64());

            Process.Start("shell:AppsFolder\\" + aumid);

            IntPtr hwnd = IntPtr.Zero;
            for (int i = 0; i < 80 && hwnd == IntPtr.Zero; i++)
            {
                foreach (WinInfo w in EnumDefaultWindowsInfo())
                {
                    if (w.ClassName != "ApplicationFrameWindow") continue;
                    if (before.Contains(w.Handle.ToInt64())) continue;
                    if (w.Width < 200 || w.Height < 200) continue;
                    hwnd = w.Handle;
                    break;
                }
                if (hwnd == IntPtr.Zero) Thread.Sleep(250);
            }
            if (hwnd == IntPtr.Zero) throw new Exception("no new store window (already running?)");

            WaitStableRect(hwnd, 6000);
            Native.SetWindowPos(hwnd, (IntPtr)1, 0, 0, 0, 0, Native.SWP_NOSIZE | Native.SWP_NOACTIVATE);
            st.StoreHwnd = hwnd;
            st.StoreRoot = AutomationElement.FromHandle(hwnd);
            if (st.StoreRoot == null) throw new Exception("UIA root not available");
            if (st.StoreLast != null) { st.StoreLast.Dispose(); st.StoreLast = null; }
            st.StoreLast = CaptureWindowBitmap(hwnd);

            WinInfo info = Describe(hwnd);
            Dictionary<string, object> o = OK();
            o["hwnd"] = "0x" + hwnd.ToInt64().ToString("X");
            o["title"] = info.Title;
            o["w"] = info.Width;
            o["h"] = info.Height;
            return o;
        }

        private static object ServeStoreInvoke(ServeState st, Dictionary<string, object> req)
        {
            if (st.StoreRoot == null)
            {
                if (st.StoreHwnd == IntPtr.Zero) throw new Exception("store app not open");
                st.StoreRoot = AutomationElement.FromHandle(st.StoreHwnd);
                if (st.StoreRoot == null) throw new Exception("UIA root not available");
            }

            string id = S(req, "automationId", null);
            string name = S(req, "name", null);
            if (id == null && name == null) throw new Exception("missing automationId or name");

            Condition cond = id != null
                ? (Condition)new PropertyCondition(AutomationElement.AutomationIdProperty, id)
                : new PropertyCondition(AutomationElement.NameProperty, name);
            AutomationElement el = st.StoreRoot.FindFirst(TreeScope.Descendants, cond);
            if (el == null) throw new Exception("element not found: " + (id != null ? id : name));

            bool invoked = InvokeElement(el);
            Thread.Sleep(700);

            Bitmap shot = CaptureWindowBitmap(st.StoreHwnd);
            double diff = 0;
            if (st.StoreLast != null) diff = DiffBitmaps(st.StoreLast, shot, null).DiffPercent / 100.0;
            if (st.StoreLast != null) st.StoreLast.Dispose();
            st.StoreLast = shot;

            string stateId = S(req, "stateId", "");
            string state = stateId.Length > 0 ? UiaNameById(st.StoreRoot, stateId) : null;

            Dictionary<string, object> o = OK();
            o["invoked"] = invoked;
            o["diff"] = diff;
            if (state != null) o["state"] = state;
            o["name"] = el.Current.Name;
            return o;
        }

        private static object ServeStoreState(ServeState st, Dictionary<string, object> req)
        {
            if (st.StoreRoot == null) throw new Exception("store app not open");
            string id = S(req, "id", S(req, "automationId", ""));
            if (id.Length == 0) throw new Exception("missing id");
            Dictionary<string, object> o = OK();
            o["name"] = UiaNameById(st.StoreRoot, id);
            return o;
        }

        private static object ServeStoreDump(ServeState st, Dictionary<string, object> req)
        {
            if (st.StoreRoot == null) throw new Exception("store app not open");
            int maxDepth = I(req, "depth", 4);
            List<string> lines = new List<string>();
            DumpUiaLines(st.StoreRoot, 0, maxDepth, lines);
            Dictionary<string, object> o = OK();
            o["tree"] = lines;
            return o;
        }

        private static void DumpUiaLines(AutomationElement el, int depth, int maxDepth, List<string> lines)
        {
            if (depth > maxDepth || lines.Count > 300) return;
            AutomationElementCollection kids = el.FindAll(TreeScope.Children, Condition.TrueCondition);
            foreach (AutomationElement k in kids)
            {
                string type = k.Current.ControlType.ProgrammaticName.Replace("ControlType.", "");
                string name = k.Current.Name ?? "";
                string id = k.Current.AutomationId ?? "";
                lines.Add(new string(' ', depth * 2) + type + " \"" + name + "\"" + (id.Length > 0 ? " id=" + id : ""));
                DumpUiaLines(k, depth + 1, maxDepth, lines);
            }
        }

        private static object ServeStoreShot(ServeState st)
        {
            if (st.StoreHwnd == IntPtr.Zero) throw new Exception("store app not open");
            Bitmap bmp = CaptureWindowBitmap(st.StoreHwnd);
            int w = bmp.Width, h = bmp.Height;
            byte[] png;
            using (MemoryStream ms = new MemoryStream()) { bmp.Save(ms, ImageFormat.Png); png = ms.ToArray(); }
            if (st.StoreLast != null) st.StoreLast.Dispose();
            st.StoreLast = bmp;

            Dictionary<string, object> o = OK();
            o["png"] = Convert.ToBase64String(png);
            o["width"] = w;
            o["height"] = h;
            return o;
        }

        private static object ServeStoreClose(ServeState st)
        {
            if (st.StoreHwnd != IntPtr.Zero)
                Native.PostMessage(st.StoreHwnd, Native.WM_CLOSE, IntPtr.Zero, IntPtr.Zero);
            st.StoreHwnd = IntPtr.Zero;
            st.StoreRoot = null;
            return OK();
        }

        private static Bitmap CaptureWindowBitmap(IntPtr h)
        {
            WinInfo info = Describe(h);
            Bitmap bmp = new Bitmap(Math.Max(1, info.Width), Math.Max(1, info.Height), PixelFormat.Format32bppArgb);
            using (Graphics g = Graphics.FromImage(bmp))
            {
                g.Clear(Color.Black);
                IntPtr hdc = g.GetHdc();
                try { Native.PrintWindow(h, hdc, Native.PW_RENDERFULLCONTENT); }
                finally { g.ReleaseHdc(hdc); }
            }
            return bmp;
        }

        // ================= other commands =================

        private static IntPtr OpenDeskOrFail(string name)
        {
            IntPtr h = Native.OpenDesktop(name, 0, false, Native.DESKTOP_ALL_ACCESS);
            if (h == IntPtr.Zero) throw new Win32Exception(Marshal.GetLastWin32Error(), "OpenDesktop failed: " + name);
            return h;
        }

        private static int LaunchCmd(Opts o)
        {
            string name = Require(o, "desktop");
            string app = Require(o, "app");
            string exe, args;
            ResolveApp(app, out exe, out args);
            if (o.Has("args")) args = o.Get("args", "");
            Process p = LaunchOnDesktop(name, exe, args);
            Console.WriteLine("pid=" + p.Id + " desktop=" + name);
            if (o.Has("hold"))
            {
                Console.WriteLine("[hold] window stays on hidden desktop until this process exits (Ctrl+C to stop)");
                while (!p.HasExited) Thread.Sleep(500);
            }
            return 0;
        }

        private static int ShotCmd(Opts o)
        {
            string name = Require(o, "desktop");
            string outFile = Require(o, "out");
            IntPtr hDesk = OpenDeskOrFail(name);
            try
            {
                ShotResult r = Capture(hDesk, o.Get("method", "printwindow"), o.GetInt("width", 1280), o.GetInt("height", 800), outFile);
                Console.WriteLine("saved " + outFile + " windows=" + r.Windows + " nonBlack=" + r.NonBlack + "%");
            }
            finally { Native.CloseDesktop(hDesk); }
            return 0;
        }

        private static int ListCmd(Opts o)
        {
            string name = Require(o, "desktop");
            IntPtr hDesk = OpenDeskOrFail(name);
            try
            {
                List<WinInfo> wins = new List<WinInfo>();
                Native.EnumDesktopWindows(hDesk, delegate(IntPtr h, IntPtr l)
                {
                    if (Native.IsWindowVisible(h)) wins.Add(Describe(h));
                    return true;
                }, IntPtr.Zero);
                Console.WriteLine("windows on " + name + ": " + wins.Count);
                foreach (WinInfo w in wins) Console.WriteLine("  " + w);
            }
            finally { Native.CloseDesktop(hDesk); }
            return 0;
        }

        private static IntPtr ResolveTarget(IntPtr hDesk, Opts o)
        {
            if (o.Has("hwnd"))
            {
                string s = o.Get("hwnd", "0").Replace("0x", "").Replace("0X", "");
                long v = Convert.ToInt64(s, 16);
                return new IntPtr(v);
            }
            string title = o.Get("title", null);
            IntPtr found = IntPtr.Zero;
            Native.EnumDesktopWindows(hDesk, delegate(IntPtr h, IntPtr l)
            {
                if (!Native.IsWindowVisible(h)) return true;
                if (title != null && WindowTitle(h).IndexOf(title, StringComparison.OrdinalIgnoreCase) < 0) return true;
                found = h;
                return false;
            }, IntPtr.Zero);
            if (found == IntPtr.Zero) throw new Exception("target window not found");
            if (o.Has("edit"))
            {
                IntPtr e = FindChildByClass(found, "Edit");
                if (e != IntPtr.Zero) return e;
            }
            return found;
        }

        private static int ClickCmd(Opts o)
        {
            string name = Require(o, "desktop");
            int x = o.GetInt("x", 10), y = o.GetInt("y", 10);
            IntPtr hDesk = OpenDeskOrFail(name);
            try
            {
                IntPtr h = ResolveTarget(hDesk, o);
                ClickClient(h, x, y);
                Console.WriteLine("clicked hwnd=0x" + h.ToInt64().ToString("X") + " at client(" + x + "," + y + ")");
            }
            finally { Native.CloseDesktop(hDesk); }
            return 0;
        }

        private static int TypeCmd(Opts o)
        {
            string name = Require(o, "desktop");
            string text = Require(o, "text");
            IntPtr hDesk = OpenDeskOrFail(name);
            try
            {
                IntPtr h = ResolveTarget(hDesk, o);
                foreach (char c in text)
                {
                    Native.PostMessage(h, Native.WM_CHAR, (IntPtr)c, (IntPtr)1);
                    Thread.Sleep(4);
                }
                Thread.Sleep(200);
                Console.WriteLine("typed " + text.Length + " chars into hwnd=0x" + h.ToInt64().ToString("X"));
                Console.WriteLine("readback: \"" + ReadText(h) + "\"");
            }
            finally { Native.CloseDesktop(hDesk); }
            return 0;
        }

        private static int GetTextCmd(Opts o)
        {
            string name = Require(o, "desktop");
            IntPtr hDesk = OpenDeskOrFail(name);
            try
            {
                IntPtr h = ResolveTarget(hDesk, o);
                Console.WriteLine(ReadText(h));
            }
            finally { Native.CloseDesktop(hDesk); }
            return 0;
        }

        private static int DiffCmd(Opts o)
        {
            string a = Require(o, "a"), b = Require(o, "b");
            string outFile = o.Get("out", null);
            DiffResult d = DiffFiles(a, b, outFile);
            Console.WriteLine("diff pixels: " + d.DiffPixels + " (" + d.DiffPercent.ToString("0.00") + "%) bbox=" + d.BBox);
            if (outFile != null) Console.WriteLine("visual diff: " + outFile);
            return d.DiffPixels > 0 ? 0 : 1;
        }

        // 单独截某个窗口（默认桌面上的窗口也行），用于验证 WinUI3/Chromium 能否被 PrintWindow 抓到
        // 把窗口移到屏幕外（Store 应用替代隔离：用户看不见，但仍可截图/操作）
        private static int MoveWinCmd(Opts o)
        {
            IntPtr h = ResolveWindow(o);
            if (h == IntPtr.Zero) throw new Exception("window not found");
            WinInfo w = Describe(h);
            int x = o.GetInt("x", -4000), y = o.GetInt("y", -4000);
            uint flags = Native.SWP_NOACTIVATE | Native.SWP_NOZORDER;
            if (!o.Has("w") && !o.Has("h")) flags |= Native.SWP_NOSIZE;
            IntPtr after = IntPtr.Zero;
            if (o.Has("bottom")) { after = (IntPtr)1; flags &= ~Native.SWP_NOZORDER; } // HWND_BOTTOM
            bool ok = Native.SetWindowPos(h, after, x, y, o.GetInt("w", w.Width), o.GetInt("h", w.Height), flags);
            Console.WriteLine("setwindowpos=" + ok + " -> " + Describe(h));
            return ok ? 0 : 1;
        }

        private static int CloseWinCmd(Opts o)
        {
            IntPtr h = ResolveWindow(o);
            if (h == IntPtr.Zero) throw new Exception("window not found");
            Native.PostMessage(h, Native.WM_CLOSE, IntPtr.Zero, IntPtr.Zero);
            Console.WriteLine("WM_CLOSE -> 0x" + h.ToInt64().ToString("X"));
            return 0;
        }

        private static int StoreCmd(Opts o)
        {
            string aumid = Require(o, "aumid");
            string outDir = o.Get("out", Path.Combine(Path.GetDirectoryName(ExePath), "shots"));
            Directory.CreateDirectory(outDir);

            Console.WriteLine("== store compat mode ==");
            Console.WriteLine("aumid : " + aumid);
            Console.WriteLine("why   : MSIX/Store 应用无法在自定义桌面创建窗口（AppModel 限制）");
            Console.WriteLine("plan  : 正常激活 -> 窗口压到 z 序底层(不抢焦点) -> PrintWindow 截图 -> UIA 操作");

            HashSet<long> before = new HashSet<long>();
            foreach (WinInfo w in EnumDefaultWindowsInfo()) before.Add(w.Handle.ToInt64());

            Process.Start("shell:AppsFolder\\" + aumid);
            Console.WriteLine("launching ...");

            IntPtr hwnd = IntPtr.Zero;
            for (int i = 0; i < 80 && hwnd == IntPtr.Zero; i++)
            {
                foreach (WinInfo w in EnumDefaultWindowsInfo())
                {
                    if (w.ClassName != "ApplicationFrameWindow") continue;
                    if (before.Contains(w.Handle.ToInt64())) continue;
                    if (w.Width < 200 || w.Height < 200) continue;
                    hwnd = w.Handle;
                    break;
                }
                if (hwnd == IntPtr.Zero) Thread.Sleep(250);
            }
            if (hwnd == IntPtr.Zero && o.Has("title")) hwnd = ResolveWindow(o);
            if (hwnd == IntPtr.Zero)
            {
                Console.WriteLine("no new store window found (app already running? use --title)");
                return 1;
            }
            Console.WriteLine("window: " + Describe(hwnd));

            // 等窗口尺寸稳定（UWP 激活后有入场动画，过早截图会拍到一半）
            WaitStableRect(hwnd, 6000);

            // 压到底层：不激活、不改变大小，用户基本看不到，但 DWM 仍在渲染
            if (o.Has("offscreen"))
                Native.SetWindowPos(hwnd, IntPtr.Zero, -4000, -4000, 0, 0, Native.SWP_NOSIZE | Native.SWP_NOACTIVATE | Native.SWP_NOZORDER);
            else
                Native.SetWindowPos(hwnd, (IntPtr)1, 0, 0, 0, 0, Native.SWP_NOSIZE | Native.SWP_NOACTIVATE);

            AutomationElement root = AutomationElement.FromHandle(hwnd);
            if (root == null) { Console.WriteLine("UIA root not available"); return 1; }

            string shotA = Path.Combine(outDir, "store-before.png");
            SaveWindowShot(hwnd, shotA);
            Console.WriteLine("shot1  : " + shotA);

            string stateId = o.Get("state-id", null);
            string stateBefore = stateId != null ? UiaNameByIdWait(root, stateId, 3000) : null;
            if (stateBefore != null) Console.WriteLine("state0 : " + stateBefore);

            bool acted = false;
            if (o.Has("automation-id") || o.Has("name"))
            {
                Condition cond = o.Has("automation-id")
                    ? (Condition)new PropertyCondition(AutomationElement.AutomationIdProperty, o.Get("automation-id", ""))
                    : new PropertyCondition(AutomationElement.NameProperty, o.Get("name", ""));
                AutomationElement el = root.FindFirst(TreeScope.Descendants, cond);
                if (el == null) { Console.WriteLine("element not found"); return 1; }
                Console.WriteLine("element: name=\"" + el.Current.Name + "\" type=" + el.Current.ControlType.ProgrammaticName + " id=" + el.Current.AutomationId);
                acted = InvokeElement(el);
                Console.WriteLine("invoked=" + acted);
                Thread.Sleep(o.GetInt("settle", 800));
            }

            string stateAfter = stateId != null ? UiaNameById(root, stateId) : null;
            if (stateAfter != null) Console.WriteLine("state1 : " + stateAfter);

            string shotB = Path.Combine(outDir, "store-after.png");
            SaveWindowShot(hwnd, shotB);
            Console.WriteLine("shot2  : " + shotB);

            DiffResult d = DiffFiles(shotA, shotB, Path.Combine(outDir, "store-diff.png"));
            Console.WriteLine();
            Console.WriteLine("pixel diff : " + d.DiffPixels + " px (" + d.DiffPercent.ToString("0.00") + "%)  bbox=" + d.BBox);
            bool stateChanged = stateBefore != null && stateAfter != null && stateBefore != stateAfter;
            Console.WriteLine("state changed: " + (stateChanged ? "YES" : "NO"));
            Console.WriteLine("visual change: " + (d.DiffPixels > 0 ? "YES" : "NO"));

            bool ok = d.DiffPixels > 0 || stateChanged;
            Console.WriteLine();
            Console.WriteLine(ok ? "RESULT: PASS (store app driven without stealing focus)" : "RESULT: FAIL");

            if (o.Has("close"))
            {
                Native.PostMessage(hwnd, Native.WM_CLOSE, IntPtr.Zero, IntPtr.Zero);
                Console.WriteLine("WM_CLOSE sent");
            }
            return ok ? 0 : 1;
        }

        private static List<WinInfo> EnumDefaultWindowsInfo()
        {
            List<WinInfo> wins = new List<WinInfo>();
            Native.EnumWindows(delegate(IntPtr h, IntPtr l)
            {
                if (Native.IsWindowVisible(h)) wins.Add(Describe(h));
                return true;
            }, IntPtr.Zero);
            return wins;
        }

        private static string UiaNameById(AutomationElement root, string id)
        {
            Condition c = new PropertyCondition(AutomationElement.AutomationIdProperty, id);
            AutomationElement el = root.FindFirst(TreeScope.Descendants, c);
            return el == null ? null : el.Current.Name;
        }

        private static string UiaNameByIdWait(AutomationElement root, string id, int timeoutMs)
        {
            Stopwatch sw = Stopwatch.StartNew();
            while (sw.ElapsedMilliseconds < timeoutMs)
            {
                string n = UiaNameById(root, id);
                if (n != null) return n;
                Thread.Sleep(200);
            }
            return null;
        }

        // 等窗口矩形稳定，避免拍到 UWP 的入场动画
        private static void WaitStableRect(IntPtr h, int timeoutMs)
        {
            Native.RECT last;
            if (!Native.GetWindowRect(h, out last)) return;
            int stable = 0;
            Stopwatch sw = Stopwatch.StartNew();
            while (sw.ElapsedMilliseconds < timeoutMs)
            {
                Thread.Sleep(250);
                Native.RECT now;
                if (!Native.GetWindowRect(h, out now)) return;
                if (now.Left == last.Left && now.Top == last.Top && now.Right == last.Right && now.Bottom == last.Bottom)
                {
                    stable++;
                    if (stable >= 3) return;
                }
                else
                {
                    stable = 0;
                    last = now;
                }
            }
        }

        private static bool InvokeElement(AutomationElement el)
        {
            object pat;
            if (el.TryGetCurrentPattern(InvokePattern.Pattern, out pat)) { ((InvokePattern)pat).Invoke(); return true; }
            if (el.TryGetCurrentPattern(TogglePattern.Pattern, out pat)) { ((TogglePattern)pat).Toggle(); return true; }
            if (el.TryGetCurrentPattern(SelectionItemPattern.Pattern, out pat)) { ((SelectionItemPattern)pat).Select(); return true; }
            if (el.TryGetCurrentPattern(ValuePattern.Pattern, out pat)) { ((ValuePattern)pat).SetValue(""); return true; }
            return false;
        }

        private static bool SaveWindowShot(IntPtr h, string outFile)
        {
            WinInfo info = Describe(h);
            using (Bitmap bmp = new Bitmap(Math.Max(1, info.Width), Math.Max(1, info.Height), PixelFormat.Format32bppArgb))
            {
                bool ok;
                using (Graphics g = Graphics.FromImage(bmp))
                {
                    g.Clear(Color.Black);
                    IntPtr hdc = g.GetHdc();
                    try { ok = Native.PrintWindow(h, hdc, Native.PW_RENDERFULLCONTENT); }
                    finally { g.ReleaseHdc(hdc); }
                }
                bmp.Save(outFile, ImageFormat.Png);
                return ok;
            }
        }

        private static IntPtr ResolveWindow(Opts o)
        {
            if (o.Has("hwnd"))
            {
                string s = o.Get("hwnd", "0").Replace("0x", "").Replace("0X", "");
                return new IntPtr(Convert.ToInt64(s, 16));
            }
            string title = o.Get("title", "");
            IntPtr h = IntPtr.Zero;
            Native.EnumWindows(delegate(IntPtr w, IntPtr l)
            {
                if (!Native.IsWindowVisible(w)) return true;
                if (title != "" && WindowTitle(w).IndexOf(title, StringComparison.OrdinalIgnoreCase) < 0) return true;
                h = w;
                return false;
            }, IntPtr.Zero);
            return h;
        }

        // UIAutomation 兜底：UWP / 自绘界面不认 WM_LBUTTONDOWN，用 UIA 的模式直接操作
        private static int UiaCmd(Opts o)
        {
            IntPtr h = ResolveWindow(o);
            if (h == IntPtr.Zero) throw new Exception("window not found");

            AutomationElement root = AutomationElement.FromHandle(h);
            if (root == null) throw new Exception("UIA root not available for this window");

            if (o.Has("dump") || (!o.Has("name") && !o.Has("automation-id")))
            {
                Console.WriteLine("UIA tree of " + Describe(h));
                DumpUia(root, 0, o.GetInt("depth", 3));
                return 0;
            }

            Condition cond = o.Has("automation-id")
                ? (Condition)new PropertyCondition(AutomationElement.AutomationIdProperty, o.Get("automation-id", ""))
                : new PropertyCondition(AutomationElement.NameProperty, o.Get("name", ""));

            AutomationElement el = root.FindFirst(TreeScope.Descendants, cond);
            if (el == null) { Console.WriteLine("element not found"); return 1; }

            Console.WriteLine("found: name=\"" + el.Current.Name + "\" type=" + el.Current.ControlType.ProgrammaticName + " id=" + el.Current.AutomationId);

            if (o.Has("invoke"))
            {
                object pat;
                if (el.TryGetCurrentPattern(InvokePattern.Pattern, out pat))
                {
                    ((InvokePattern)pat).Invoke();
                    Console.WriteLine("invoked");
                }
                else if (el.TryGetCurrentPattern(TogglePattern.Pattern, out pat))
                {
                    ((TogglePattern)pat).Toggle();
                    Console.WriteLine("toggled");
                }
                else if (el.TryGetCurrentPattern(SelectionItemPattern.Pattern, out pat))
                {
                    ((SelectionItemPattern)pat).Select();
                    Console.WriteLine("selected");
                }
                else
                {
                    Console.WriteLine("no invoke/toggle/select pattern");
                    return 2;
                }
            }
            return 0;
        }

        private static void DumpUia(AutomationElement el, int depth, int maxDepth)
        {
            if (depth > maxDepth) return;
            AutomationElementCollection kids = el.FindAll(TreeScope.Children, Condition.TrueCondition);
            foreach (AutomationElement k in kids)
            {
                StringBuilder line = new StringBuilder();
                line.Append(new string(' ', depth * 2));
                line.Append(k.Current.ControlType.ProgrammaticName.Replace("ControlType.", ""));
                line.Append(" name=\"").Append(k.Current.Name).Append("\"");
                if (!string.IsNullOrEmpty(k.Current.AutomationId)) line.Append(" id=").Append(k.Current.AutomationId);
                Console.WriteLine(line.ToString());
                DumpUia(k, depth + 1, maxDepth);
            }
        }

        private static int FindCmd(Opts o)
        {
            string title = o.Get("title", "");
            string cls = o.Get("class", "");
            IntPtr h = IntPtr.Zero;
            Native.EnumWindows(delegate(IntPtr w, IntPtr l)
            {
                if (!Native.IsWindowVisible(w)) return true;
                if (title != "" && WindowTitle(w).IndexOf(title, StringComparison.OrdinalIgnoreCase) < 0) return true;
                if (cls != "")
                {
                    StringBuilder sb = new StringBuilder(256);
                    Native.GetClassName(w, sb, 256);
                    if (!string.Equals(sb.ToString(), cls, StringComparison.OrdinalIgnoreCase)) return true;
                }
                h = w;
                return false;
            }, IntPtr.Zero);
            if (h == IntPtr.Zero) { Console.WriteLine("not found"); return 1; }
            Console.WriteLine("0x" + h.ToInt64().ToString("X") + " " + Describe(h));
            return 0;
        }

        private static int ShotWinCmd(Opts o)
        {
            string outFile = Require(o, "out");
            IntPtr h = IntPtr.Zero;
            if (o.Has("hwnd"))
            {
                string s = o.Get("hwnd", "0").Replace("0x", "").Replace("0X", "");
                h = new IntPtr(Convert.ToInt64(s, 16));
            }
            else if (o.Has("pid"))
            {
                h = FindTopWindowOnDefaultDesktop((uint)o.GetInt("pid", 0));
            }
            else if (o.Has("title"))
            {
                string t = o.Get("title", "");
                Native.EnumWindows(delegate(IntPtr w, IntPtr l)
                {
                    if (!Native.IsWindowVisible(w)) return true;
                    if (WindowTitle(w).IndexOf(t, StringComparison.OrdinalIgnoreCase) >= 0) { h = w; return false; }
                    return true;
                }, IntPtr.Zero);
            }
            if (h == IntPtr.Zero) throw new Exception("window not found");

            WinInfo info = Describe(h);
            using (Bitmap bmp = new Bitmap(Math.Max(1, info.Width), Math.Max(1, info.Height), PixelFormat.Format32bppArgb))
            {
                bool ok;
                using (Graphics g = Graphics.FromImage(bmp))
                {
                    g.Clear(Color.Black);
                    IntPtr hdc = g.GetHdc();
                    try { ok = Native.PrintWindow(h, hdc, Native.PW_RENDERFULLCONTENT); }
                    finally { g.ReleaseHdc(hdc); }
                }
                bmp.Save(outFile, ImageFormat.Png);
                Console.WriteLine("window  : " + info);
                Console.WriteLine("printwindow=" + ok + " size=" + info.Width + "x" + info.Height);
                Console.WriteLine("nonBlack=" + NonBlackPercent(bmp) + "%  -> " + outFile);
            }
            return 0;
        }

        private static string Require(Opts o, string key)
        {
            if (!o.Has(key)) throw new Exception("missing --" + key);
            return o.Get(key, "");
        }

        // ================= built-in target window =================
        // A plain Win32 window with an Edit control; used to validate the pipeline
        // without depending on OS apps (modern Notepad is a packaged app).

        private static Native.WndProcDelegate s_wndProc = WndProc;
        private static IntPtr s_edit = IntPtr.Zero;

        private static IntPtr WndProc(IntPtr hWnd, uint msg, IntPtr wParam, IntPtr lParam)
        {
            if (msg == Native.WM_CLOSE) { Native.DestroyWindow(hWnd); return IntPtr.Zero; }
            return Native.DefWindowProc(hWnd, msg, wParam, lParam);
        }

        private static int RunTarget()
        {
            IntPtr hInst = Native.GetModuleHandle(null);
            Native.WNDCLASSEX wc = new Native.WNDCLASSEX();
            wc.cbSize = (uint)Marshal.SizeOf(typeof(Native.WNDCLASSEX));
            wc.lpfnWndProc = Marshal.GetFunctionPointerForDelegate(s_wndProc);
            wc.hInstance = hInst;
            wc.lpszClassName = "HdAutoTargetWnd";
            wc.hbrBackground = (IntPtr)6; // COLOR_WINDOW+1
            if (Native.RegisterClassEx(ref wc) == 0) throw new Win32Exception(Marshal.GetLastWin32Error(), "RegisterClassEx failed");

            IntPtr hwnd = Native.CreateWindowEx(0, "HdAutoTargetWnd", "HdAuto Target", Native.WS_OVERLAPPEDWINDOW,
                60, 60, 720, 460, IntPtr.Zero, IntPtr.Zero, hInst, IntPtr.Zero);
            if (hwnd == IntPtr.Zero) throw new Win32Exception(Marshal.GetLastWin32Error(), "CreateWindowEx failed");

            s_edit = Native.CreateWindowEx(Native.WS_EX_CLIENTEDGE, "EDIT", "",
                Native.WS_CHILD | Native.WS_VISIBLE | Native.WS_VSCROLL | Native.ES_MULTILINE | Native.ES_AUTOVSCROLL | Native.WS_TABSTOP,
                12, 12, 680, 390, hwnd, (IntPtr)1001, hInst, IntPtr.Zero);
            if (s_edit == IntPtr.Zero) throw new Win32Exception(Marshal.GetLastWin32Error(), "CreateWindowEx(EDIT) failed");

            Native.ShowWindow(hwnd, Native.SW_SHOW);
            Native.UpdateWindow(hwnd);

            Native.MSG msg;
            while (Native.GetMessage(out msg, IntPtr.Zero, 0, 0) != IntPtr.Zero)
            {
                Native.TranslateMessage(ref msg);
                Native.DispatchMessage(ref msg);
            }
            return 0;
        }
    }
}
