param()
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8
$ErrorActionPreference = 'Stop'

Add-Type -TypeDefinition @'
using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Imaging;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;

public static class AaimHidden
{
    private const int GENERIC_ALL = 0x10000000;
    private const uint WM_MOUSEMOVE = 0x0200;
    private const uint WM_LBUTTONDOWN = 0x0201;
    private const uint WM_LBUTTONUP = 0x0202;
    private const uint WM_CHAR = 0x0102;
    private const uint WM_KEYDOWN = 0x0100;
    private const uint WM_KEYUP = 0x0101;
    private const uint WM_COPY = 0x0301;
    private const uint WM_PASTE = 0x0302;
    private const uint WM_GETTEXT = 0x000D;
    private const uint EM_SETSEL = 0x00B1;
    private const int CWP_SKIPINVISIBLE = 0x0001;
    private const uint SRCCOPY = 0x00CC0020;
    private const int PW_RENDERFULLCONTENT = 2;

    private delegate bool EnumProc(IntPtr hWnd, IntPtr lParam);

    [StructLayout(LayoutKind.Sequential)]
    private struct RECT { public int Left, Top, Right, Bottom; }

    [StructLayout(LayoutKind.Sequential)]
    private struct POINT { public int X, Y; }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct STARTUPINFO
    {
        public int cb;
        public string lpReserved;
        public string lpDesktop;
        public string lpTitle;
        public int dwX, dwY, dwXSize, dwYSize, dwXCountChars, dwYCountChars, dwFillAttribute, dwFlags;
        public short wShowWindow, cbReserved2;
        public IntPtr lpReserved2, hStdInput, hStdOutput, hStdError;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct PROCESS_INFORMATION
    {
        public IntPtr hProcess, hThread;
        public int dwProcessId, dwThreadId;
    }

    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern IntPtr CreateDesktop(string name, IntPtr device, IntPtr devmode, int flags, uint access, IntPtr sa);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool CloseDesktop(IntPtr h);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool EnumDesktopWindows(IntPtr hDesk, EnumProc cb, IntPtr l);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool EnumChildWindows(IntPtr hWnd, EnumProc cb, IntPtr l);

    [DllImport("user32.dll")]
    private static extern bool IsWindowVisible(IntPtr h);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern int GetWindowText(IntPtr h, StringBuilder s, int n);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern int GetClassName(IntPtr h, StringBuilder s, int n);

    [DllImport("user32.dll")]
    private static extern bool GetWindowRect(IntPtr h, out RECT r);

    [DllImport("user32.dll")]
    private static extern uint GetWindowThreadProcessId(IntPtr h, out uint pid);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool PrintWindow(IntPtr h, IntPtr hdc, uint flags);

    [DllImport("user32.dll")]
    private static extern IntPtr GetWindowDC(IntPtr h);

    [DllImport("user32.dll")]
    private static extern int ReleaseDC(IntPtr h, IntPtr dc);

    [DllImport("gdi32.dll")]
    private static extern bool BitBlt(IntPtr dst, int x, int y, int w, int h, IntPtr src, int sx, int sy, uint rop);

    [DllImport("user32.dll")]
    private static extern bool ScreenToClient(IntPtr h, ref POINT p);

    [DllImport("user32.dll")]
    private static extern IntPtr ChildWindowFromPointEx(IntPtr h, POINT p, uint flags);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern bool PostMessage(IntPtr h, uint msg, IntPtr w, IntPtr l);

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool CreateProcess(string app, string cmd, IntPtr pa, IntPtr ta, bool inherit,
        uint flags, IntPtr env, string cwd, ref STARTUPINFO si, out PROCESS_INFORMATION pi);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool TerminateProcess(IntPtr h, uint code);

    [DllImport("kernel32.dll")]
    private static extern bool CloseHandle(IntPtr h);

    private static IntPtr desk = IntPtr.Zero;
    private static IntPtr proc = IntPtr.Zero;
    private static IntPtr thread = IntPtr.Zero;
    private static IntPtr hwnd = IntPtr.Zero;
    private static int pid = 0;
    private static int offX = 0;
    private static int offY = 0;
    private static Bitmap lastShot = null;

    private static Dictionary<string, object> Ok(string text)
    {
        var d = new Dictionary<string, object>();
        d["ok"] = true;
        d["text"] = text;
        return d;
    }

    private static Dictionary<string, object> Err(string text)
    {
        var d = new Dictionary<string, object>();
        d["ok"] = false;
        d["error"] = text;
        return d;
    }

    private static string WinText(IntPtr h)
    {
        var sb = new StringBuilder(8192);
        GetWindowText(h, sb, sb.Capacity);
        return sb.ToString();
    }

    private static string ClassName(IntPtr h)
    {
        var sb = new StringBuilder(512);
        GetClassName(h, sb, sb.Capacity);
        return sb.ToString();
    }

    private static List<Dictionary<string, object>> WindowsList()
    {
        var list = new List<Dictionary<string, object>>();
        if (desk == IntPtr.Zero) return list;
        EnumDesktopWindows(desk, delegate(IntPtr h, IntPtr l)
        {
            if (!IsWindowVisible(h)) return true;
            string title = WinText(h);
            if (String.IsNullOrWhiteSpace(title)) return true;
            RECT r;
            if (!GetWindowRect(h, out r)) return true;
            if (r.Right <= r.Left || r.Bottom <= r.Top) return true;
            uint p;
            GetWindowThreadProcessId(h, out p);
            var d = new Dictionary<string, object>();
            d["hwnd"] = h.ToInt64();
            d["title"] = title;
            d["class"] = ClassName(h);
            d["pid"] = (int)p;
            d["x"] = r.Left; d["y"] = r.Top;
            d["w"] = r.Right - r.Left;
            d["h"] = r.Bottom - r.Top;
            list.Add(d);
            return true;
        }, IntPtr.Zero);
        return list;
    }

    private static Bitmap Capture(out int ox, out int oy)
    {
        ox = 0; oy = 0;
        var wins = WindowsList();
        if (wins.Count == 0) return null;
        int minX = int.MaxValue, minY = int.MaxValue, maxX = int.MinValue, maxY = int.MinValue;
        foreach (var w in wins)
        {
            int x = (int)w["x"], y = (int)w["y"], ww = (int)w["w"], hh = (int)w["h"];
            if (x < minX) minX = x;
            if (y < minY) minY = y;
            if (x + ww > maxX) maxX = x + ww;
            if (y + hh > maxY) maxY = y + hh;
        }
        if (minX == int.MaxValue) return null;
        int width = maxX - minX;
        int height = maxY - minY;
        if (width <= 0 || height <= 0 || width > 4096 || height > 4096) return null;
        var canvas = new Bitmap(width, height, PixelFormat.Format32bppArgb);
        using (var g = Graphics.FromImage(canvas))
        {
            g.Clear(Color.FromArgb(255, 24, 24, 24));
            for (int i = wins.Count - 1; i >= 0; i--)
            {
                var w = wins[i];
                int x = (int)w["x"] - minX;
                int y = (int)w["y"] - minY;
                int ww = (int)w["w"];
                int hh = (int)w["h"];
                if (ww <= 0 || hh <= 0) continue;
                IntPtr h = new IntPtr((long)w["hwnd"]);
                using (var bmp = new Bitmap(ww, hh, PixelFormat.Format32bppArgb))
                {
                    using (var gb = Graphics.FromImage(bmp))
                    {
                        IntPtr dc = gb.GetHdc();
                        bool ok = false;
                        try { ok = PrintWindow(h, dc, PW_RENDERFULLCONTENT); }
                        catch { ok = false; }
                        gb.ReleaseHdc(dc);
                        if (!ok)
                        {
                            IntPtr src = GetWindowDC(h);
                            if (src != IntPtr.Zero)
                            {
                                IntPtr dc2 = gb.GetHdc();
                                try { BitBlt(dc2, 0, 0, ww, hh, src, 0, 0, SRCCOPY); }
                                finally { gb.ReleaseHdc(dc2); }
                                ReleaseDC(h, src);
                            }
                        }
                    }
                    g.DrawImageUnscaled(bmp, x, y);
                }
            }
        }
        ox = minX; oy = minY;
        return canvas;
    }

    private static string Png(Bitmap bmp)
    {
        using (var ms = new MemoryStream())
        {
            bmp.Save(ms, ImageFormat.Png);
            return Convert.ToBase64String(ms.ToArray());
        }
    }

    private static double Diff(Bitmap a, Bitmap b)
    {
        if (a == null || b == null) return 0;
        if (a.Width != b.Width || a.Height != b.Height) return 1.0;
        long changed = 0, total = 0;
        for (int y = 0; y < a.Height; y += 4)
        {
            for (int x = 0; x < a.Width; x += 4)
            {
                total++;
                if (a.GetPixel(x, y).ToArgb() != b.GetPixel(x, y).ToArgb()) changed++;
            }
        }
        return total == 0 ? 0 : (double)changed / total;
    }

    private static IntPtr FindEdit(IntPtr parent)
    {
        IntPtr found = IntPtr.Zero;
        EnumChildWindows(parent, delegate(IntPtr h, IntPtr l)
        {
            string cls = ClassName(h).ToLowerInvariant();
            if (cls.Contains("edit") || cls.Contains("richedit"))
            {
                found = h;
                return false;
            }
            return true;
        }, IntPtr.Zero);
        return found;
    }

    public static Dictionary<string, object> Start(string exe, string args)
    {
        Stop();
        if (String.IsNullOrWhiteSpace(exe)) exe = "notepad.exe";
        string name = "AaimHidden-" + DateTime.Now.Ticks;
        desk = CreateDesktop(name, IntPtr.Zero, IntPtr.Zero, 0, GENERIC_ALL, IntPtr.Zero);
        if (desk == IntPtr.Zero) return Err("CreateDesktopW 失败：" + Marshal.GetLastWin32Error());
        var si = new STARTUPINFO();
        si.cb = Marshal.SizeOf(typeof(STARTUPINFO));
        si.lpDesktop = "winsta0\\" + name;
        var pi = new PROCESS_INFORMATION();
        string cmd = String.IsNullOrWhiteSpace(args) ? exe : exe + " " + args;
        bool ok = CreateProcess(exe, cmd, IntPtr.Zero, IntPtr.Zero, false, 0, IntPtr.Zero,
            Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), ref si, out pi);
        if (!ok)
        {
            CloseDesktop(desk); desk = IntPtr.Zero;
            return Err("CreateProcessW 失败：" + Marshal.GetLastWin32Error());
        }
        proc = pi.hProcess; thread = pi.hThread; pid = pi.dwProcessId;
        for (int i = 0; i < 50 && hwnd == IntPtr.Zero; i++)
        {
            var list = WindowsList();
            foreach (var w in list)
            {
                if ((int)w["pid"] == pid)
                {
                    hwnd = new IntPtr((long)w["hwnd"]);
                    break;
                }
            }
            if (hwnd == IntPtr.Zero) Thread.Sleep(100);
        }
        var res = new Dictionary<string, object>();
        res["ok"] = hwnd != IntPtr.Zero;
        res["pid"] = pid;
        res["desktop"] = name;
        res["windows"] = WindowsList();
        if (hwnd == IntPtr.Zero) res["error"] = "进程已启动，但 5 秒内没有隐藏窗口（单实例应用或该程序拒绝隐藏桌面）";
        return res;
    }

    public static Dictionary<string, object> Windows()
    {
        var d = new Dictionary<string, object>();
        d["ok"] = desk != IntPtr.Zero;
        d["pid"] = pid;
        d["windows"] = WindowsList();
        return d;
    }

    public static Dictionary<string, object> Shot()
    {
        if (desk == IntPtr.Zero) return Err("隐藏桌面未启动");
        int ox, oy;
        var bmp = Capture(out ox, out oy);
        if (bmp == null) return Err("没有可截图的隐藏窗口");
        offX = ox; offY = oy;
        lastShot = bmp;
        var d = new Dictionary<string, object>();
        d["ok"] = true;
        d["png"] = Png(bmp);
        d["width"] = bmp.Width;
        d["height"] = bmp.Height;
        d["offsetX"] = ox;
        d["offsetY"] = oy;
        d["windows"] = WindowsList();
        return d;
    }

    public static Dictionary<string, object> Click(int x, int y)
    {
        if (hwnd == IntPtr.Zero) return Err("没有目标窗口，请先 start");
        int sx = x + offX, sy = y + offY;
        var pt = new POINT(); pt.X = sx; pt.Y = sy;
        var cp = pt;
        ScreenToClient(hwnd, ref cp);
        IntPtr child = ChildWindowFromPointEx(hwnd, cp, CWP_SKIPINVISIBLE);
        IntPtr target = child != IntPtr.Zero ? child : hwnd;
        var c2 = pt;
        ScreenToClient(target, ref c2);
        int lp = ((c2.Y & 0xffff) << 16) | (c2.X & 0xffff);
        PostMessage(target, WM_MOUSEMOVE, IntPtr.Zero, new IntPtr(lp));
        PostMessage(target, WM_LBUTTONDOWN, new IntPtr(1), new IntPtr(lp));
        PostMessage(target, WM_LBUTTONUP, IntPtr.Zero, new IntPtr(lp));
        Thread.Sleep(300);
        int ox, oy;
        var after = Capture(out ox, out oy);
        var d = new Dictionary<string, object>();
        d["ok"] = true;
        d["target"] = target.ToInt64();
        d["diff"] = Diff(lastShot, after);
        d["text"] = WinText(target);
        return d;
    }

    public static Dictionary<string, object> TypeText(string text)
    {
        if (hwnd == IntPtr.Zero) return Err("没有目标窗口，请先 start");
        IntPtr edit = FindEdit(hwnd);
        if (edit == IntPtr.Zero) edit = hwnd;
        var before = Capture(out offX, out offY);
        foreach (char ch in text)
        {
            char c = ch == '\n' ? '\r' : ch;
            PostMessage(edit, WM_CHAR, new IntPtr(c), new IntPtr(1));
            Thread.Sleep(6);
        }
        Thread.Sleep(300);
        int ox, oy;
        var after = Capture(out ox, out oy);
        var d = new Dictionary<string, object>();
        d["ok"] = true;
        d["text"] = WinText(edit);
        d["diff"] = Diff(before, after);
        return d;
    }

    public static Dictionary<string, object> Key(string combo)
    {
        if (hwnd == IntPtr.Zero) return Err("没有目标窗口，请先 start");
        IntPtr edit = FindEdit(hwnd);
        if (edit == IntPtr.Zero) edit = hwnd;
        string c = (combo == null ? "" : combo.ToLowerInvariant());
        var before = Capture(out offX, out offY);
        if (c.Contains("ctrl+c"))
        {
            PostMessage(edit, WM_COPY, IntPtr.Zero, IntPtr.Zero);
        }
        else if (c.Contains("ctrl+v"))
        {
            PostMessage(edit, WM_PASTE, IntPtr.Zero, IntPtr.Zero);
        }
        else if (c.Contains("ctrl+a"))
        {
            PostMessage(edit, EM_SETSEL, new IntPtr(0), new IntPtr(-1));
        }
        else
        {
            int vk = 0;
            if (c.Contains("enter")) vk = 0x0D;
            else if (c.Contains("tab")) vk = 0x09;
            else if (c.Contains("esc")) vk = 0x1B;
            else if (c.Contains("back")) vk = 0x08;
            else if (c.Length == 1) vk = (int)Char.ToUpperInvariant(c[0]);
            if (vk != 0)
            {
                PostMessage(edit, WM_KEYDOWN, new IntPtr(vk), new IntPtr(1));
                PostMessage(edit, WM_KEYUP, new IntPtr(vk), new IntPtr(1));
            }
            else return Err("隐藏桌面暂不支持该组合键：" + combo);
        }
        Thread.Sleep(300);
        int ox, oy;
        var after = Capture(out ox, out oy);
        var d = new Dictionary<string, object>();
        d["ok"] = true;
        d["text"] = WinText(edit);
        d["diff"] = Diff(before, after);
        return d;
    }

    public static Dictionary<string, object> Stop()
    {
        if (proc != IntPtr.Zero)
        {
            try { TerminateProcess(proc, 0); } catch { }
            CloseHandle(proc);
        }
        if (thread != IntPtr.Zero) CloseHandle(thread);
        if (desk != IntPtr.Zero) CloseDesktop(desk);
        proc = IntPtr.Zero; thread = IntPtr.Zero; desk = IntPtr.Zero; hwnd = IntPtr.Zero;
        pid = 0; offX = 0; offY = 0; lastShot = null;
        return Ok("隐藏桌面已关闭");
    }
}

'@ -ReferencedAssemblies System.Drawing

function Emit($o) {
    try { $o | ConvertTo-Json -Compress -Depth 8 } catch { Write-Output '{"ok":false,"error":"json"}' }
}

while ($true) {
    $line = [Console]::In.ReadLine()
    if ($null -eq $line) { break }
    $line = $line.Trim()
    if ($line -eq '') { continue }
    try {
        $req = $line | ConvertFrom-Json
        $cmd = [string]$req.cmd
        switch ($cmd) {
            'ping' { Emit @{ ok = $true } }
            'start' { Emit ([AaimHidden]::Start([string]$req.exe, [string]$req.args)) }
            'windows' { Emit ([AaimHidden]::Windows()) }
            'shot' { Emit ([AaimHidden]::Shot()) }
            'click' { Emit ([AaimHidden]::Click([int]$req.x, [int]$req.y)) }
            'type' { Emit ([AaimHidden]::TypeText([string]$req.text)) }
            'key' { Emit ([AaimHidden]::Key([string]$req.combo)) }
            'stop' { Emit ([AaimHidden]::Stop()) }
            default { Emit @{ ok = $false; error = 'unknown cmd' } }
        }
    } catch {
        Emit @{ ok = $false; error = $_.Exception.Message }
    }
}
