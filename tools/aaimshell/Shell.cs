using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Net;
using System.Runtime.InteropServices;
using System.Threading;
using System.Windows.Forms;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

namespace AaimShell
{
    internal static class Program
    {
        internal const string AppId = "TSAI.Aaim.Desktop";
        internal static CoreWebView2Environment Env;
        internal static string Url;
        internal static readonly List<BrowserWindow> Windows = new List<BrowserWindow>();
        internal static bool SelftestDone;
        internal static bool WinTestDone;
        internal static bool StartHidden;
        internal static bool Quitting;
        internal static NotifyIcon Tray;

        private static bool ownsServer;
        private static string serverRoot;
        private static IntPtr job;
        private static Process server;
        private static System.Windows.Forms.Timer healthTimer;
        private static int failCount;
        internal static BootContext Boot;

        internal static void Log(string message)
        {
            try
            {
                string dir = Path.Combine(
                    Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Aaim");
                Directory.CreateDirectory(dir);
                File.AppendAllText(Path.Combine(dir, "shell.log"),
                    DateTime.Now.ToString("HH:mm:ss.fff") + "  " + message + "\r\n");
            }
            catch { }
        }

        [STAThread]
        private static void Main(string[] args)
        {
            try { ServicePointManager.SecurityProtocol = SecurityProtocolType.Tls12; }
            catch { }
            Native.SetCurrentProcessExplicitAppUserModelID(AppId);

            AppDomain.CurrentDomain.UnhandledException += delegate(object s, UnhandledExceptionEventArgs e)
            {
                Log("UNHANDLED: " + e.ExceptionObject);
            };
            Application.ThreadException += delegate(object s, ThreadExceptionEventArgs e)
            {
                Log("UI THREAD EXCEPTION: " + e.Exception);
            };
            AppDomain.CurrentDomain.ProcessExit += delegate { Log("=== process exit ==="); };

            Log("=== start " + string.Join(" ", args) + " ===");
            StartHidden = Array.Exists(args, delegate(string a)
            {
                return a == "--tray" || a == "--silent" || a == "--autostart-silent";
            });
            string root = AppDomain.CurrentDomain.BaseDirectory.TrimEnd(
                new char[] { Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar });
            serverRoot = root;
            int port = ReadPort();
            Url = ArgValue(args, "--url");
            if (string.IsNullOrEmpty(Url)) Url = "http://127.0.0.1:" + port + "/";

            bool up = Healthy(port);
            Log("healthy=" + up + " url=" + Url + " root=" + root);
            if (!up)
            {
                if (!StartServer(root, port))
                {
                    if (StartHidden) Log("server start failed (no java runtime)");
                    else MessageBox.Show("没有找到 Java 运行时，无法启动 Aaim 后端。\r\n请重新安装 Aaim。",
                        "Aaim", MessageBoxButtons.OK, MessageBoxIcon.Error);
                    return;
                }
            }
            if (!up && !WaitHealthy(port, 30000))
            {
                if (StartHidden) Log("server not ready in 30s");
                else MessageBox.Show("后端在 30 秒内没有就绪。\r\n窗口仍会打开，稍后刷新即可。",
                    "Aaim", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            }

            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            Application.SetUnhandledExceptionMode(UnhandledExceptionMode.CatchException);
            Application.Run(new BootContext(port));
        }

        internal sealed class BootContext : ApplicationContext
        {
            private readonly int port;

            internal BootContext(int port)
            {
                this.port = port;
                Boot = this;
                BootAsync();
            }

            private async System.Threading.Tasks.Task BootAsync()
            {
                try
                {
                    string udf = Path.Combine(
                        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                        Path.Combine("Aaim", "WebView2"));
                    Directory.CreateDirectory(udf);
                    Log("creating environment, udf=" + udf);
                    // 必须在消息循环里异步创建，不能在 UI 线程上同步等待
                    Env = await CoreWebView2Environment.CreateAsync(null, udf, null);
                    Log("environment ready: " + Env.BrowserVersionString);
                }
                catch (Exception ex)
                {
                    Log("WebView2 init failed: " + ex);
                    // 没有 WebView2 运行时 → 退回 Edge/Chrome 的 app 模式
                    FallbackToBrowser(port, ex.Message);
                    ExitThread();
                    return;
                }

                // WebView2 可用：让后端跟随外壳退出（关闭最后一个窗口 = 结束服务）
                if (ownsServer && server != null)
                {
                    job = Native.CreateKillOnCloseJob();
                    if (job != IntPtr.Zero) Native.AssignProcessToJobObject(job, server.Handle);
                }

                InitTray();
                StartHealthWatch(port);
                if (StartHidden)
                {
                    Log("started hidden; tray only");
                    return;
                }
                BrowserWindow first = CreateWindow(Url, true);
                MainForm = first;
                Log("window shown");
            }

            internal void ShowWindow()
            {
                try
                {
                    if (Windows.Count == 0)
                    {
                        BrowserWindow w = CreateWindow(Url, true);
                        MainForm = w;
                    }
                    else
                    {
                        BrowserWindow w = Windows[0];
                        w.Show();
                        if (w.WindowState == FormWindowState.Minimized)
                            w.WindowState = FormWindowState.Normal;
                        w.Activate();
                    }
                }
                catch (Exception ex) { Log("tray show failed: " + ex); }
            }

            protected override void OnMainFormClosed(object sender, EventArgs e)
            {
                if (Windows.Count > 0)
                {
                    MainForm = Windows[Windows.Count - 1];
                    return;
                }
                base.OnMainFormClosed(sender, e);
            }
        }

        private static void InitTray()
        {
            try
            {
                if (Tray != null) return;
                Tray = new NotifyIcon();
                try { Tray.Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath); }
                catch { }
                Tray.Text = "Aaim";
                ContextMenuStrip menu = new ContextMenuStrip();
                menu.Items.Add("打开 Aaim", null, delegate { ShowAaim(); });
                menu.Items.Add(new ToolStripSeparator());
                menu.Items.Add("退出 Aaim", null, delegate { QuitAaim(); });
                Tray.ContextMenuStrip = menu;
                Tray.DoubleClick += delegate { ShowAaim(); };
                Tray.Visible = true;
                Log("tray ready");
            }
            catch (Exception ex) { Log("tray init failed: " + ex); }
        }

        internal static void ShowAaim()
        {
            if (Boot != null) Boot.ShowWindow();
        }

        // 不弹任何气泡/系统通知：窗口收起后只写日志，用户主动双击托盘图标才会再出现
        internal static void ShowTrayTip()
        {
            try { Log("window hidden; no notification by design"); }
            catch { }
        }

        private static void QuitAaim()
        {
            Quitting = true;
            try
            {
                HttpWebRequest req = (HttpWebRequest)WebRequest.Create(Url.TrimEnd(new char[] { '/' }) + "/api/shutdown");
                req.Method = "POST";
                req.ContentType = "application/json";
                req.Proxy = null;
                req.Timeout = 1500;
                byte[] body = System.Text.Encoding.UTF8.GetBytes("{}");
                req.ContentLength = body.Length;
                using (Stream s = req.GetRequestStream()) s.Write(body, 0, body.Length);
                using (HttpWebResponse r = (HttpWebResponse)req.GetResponse()) { }
            }
            catch { }
            try { if (Tray != null) { Tray.Visible = false; Tray.Dispose(); Tray = null; } } catch { }
            BrowserWindow[] copy = Windows.ToArray();
            foreach (BrowserWindow w in copy) { try { w.Close(); } catch { } }
            Application.ExitThread();
        }

        internal static BrowserWindow CreateWindow(string url, bool show)
        {
            BrowserWindow w = new BrowserWindow();
            Windows.Add(w);
            w.FormClosed += delegate { Windows.Remove(w); };
            w.InitAsync(url);
            if (show)
            {
                w.Show();
                if (w.WindowState == FormWindowState.Minimized)
                    w.WindowState = FormWindowState.Normal;
                w.Activate();
            }
            return w;
        }

        private static void StartHealthWatch(int port)
        {
            healthTimer = new System.Windows.Forms.Timer();
            healthTimer.Interval = 4000;
            healthTimer.Tick += delegate
            {
                if (Healthy(port)) { failCount = 0; return; }
                failCount++;
                if (failCount == 1) Log("health down, waiting");
                if (failCount >= 3 && (server == null || server.HasExited))
                {
                    int code = -1;
                    try { if (server != null && server.HasExited) code = server.ExitCode; } catch { }
                    healthTimer.Stop();
                    // /api/shutdown 正常退出码是 0：这是用户主动退出，不能再拉起。
                    if (code == 0)
                    {
                        Log("server stopped normally, closing windows");
                        BrowserWindow[] copy = Windows.ToArray();
                        foreach (BrowserWindow w in copy)
                        {
                            try { w.Close(); } catch { }
                        }
                        return;
                    }
                    Log("server gone, restarting code=" + code);
                    failCount = 0;
                    try { if (server != null) server.Dispose(); } catch { }
                    server = null;
                    if (StartServer(serverRoot, port))
                    {
                        if (job != IntPtr.Zero && server != null)
                        {
                            try { Native.AssignProcessToJobObject(job, server.Handle); } catch { }
                        }
                        if (WaitHealthy(port, 20000))
                        {
                            Log("server restarted");
                            healthTimer.Start();
                            return;
                        }
                    }
                    Log("server restart failed, closing windows");
                    BrowserWindow[] copy2 = Windows.ToArray();
                    foreach (BrowserWindow w in copy2)
                    {
                        try { w.Close(); } catch { }
                    }
                }
            };
            healthTimer.Start();
        }

        private static void FallbackToBrowser(int port, string reason)
        {
            System.Diagnostics.Debug.WriteLine("WebView2 unavailable: " + reason);
            string url = Url;
            string[] candidates = new string[]
            {
                Environment.GetEnvironmentVariable("ProgramFiles(x86)") + "\\Microsoft\\Edge\\Application\\msedge.exe",
                Environment.GetEnvironmentVariable("ProgramFiles") + "\\Microsoft\\Edge\\Application\\msedge.exe",
                Environment.GetEnvironmentVariable("ProgramFiles") + "\\Google\\Chrome\\Application\\chrome.exe",
                Environment.GetEnvironmentVariable("ProgramFiles(x86)") + "\\Google\\Chrome\\Application\\chrome.exe",
            };
            foreach (string c in candidates)
            {
                if (!string.IsNullOrEmpty(c) && File.Exists(c))
                {
                    try
                    {
                        Process.Start(c, "--app=" + url + " --window-size=1320,860");
                        return;
                    }
                    catch { }
                }
            }
            try { Process.Start(url); }
            catch (Exception ex) { MessageBox.Show("无法打开界面：" + ex.Message, "Aaim"); }
        }

        private static bool StartServer(string root, int port)
        {
            string javaw = Path.Combine(root, Path.Combine("runtime", Path.Combine("bin", "javaw.exe")));
            if (!File.Exists(javaw))
            {
                javaw = FindOnPath("javaw.exe");
                if (javaw == null) javaw = FindOnPath("java.exe");
            }
            if (javaw == null) return false;

            string lib = Path.Combine(root, Path.Combine("app", "lib"));
            ProcessStartInfo psi = new ProcessStartInfo();
            psi.FileName = javaw;
            psi.Arguments = "-cp \"" + Path.Combine(lib, "*") + "\" aaim.MainKt --no-browser";
            psi.WorkingDirectory = root;
            psi.UseShellExecute = false;
            psi.CreateNoWindow = true;
            try { psi.EnvironmentVariables["AAIM_PORT"] = port.ToString(); }
            catch { }

            try { server = Process.Start(psi); }
            catch { return false; }
            if (server == null) return false;
            ownsServer = true;
            try
            {
                server.EnableRaisingEvents = true;
                server.Exited += delegate
                {
                    int code = -1;
                    try { code = server.ExitCode; } catch { }
                    Log("server exited, code=" + code);
                };
            }
            catch { }
            return true;
        }

        private static string FindOnPath(string name)
        {
            try
            {
                string path = Environment.GetEnvironmentVariable("PATH");
                if (string.IsNullOrEmpty(path)) return null;
                foreach (string dir in path.Split(';'))
                {
                    if (string.IsNullOrEmpty(dir)) continue;
                    string f = Path.Combine(dir.Trim(), name);
                    if (File.Exists(f)) return f;
                }
            }
            catch { }
            return null;
        }

        private static int ReadPort()
        {
            try
            {
                int p;
                if (int.TryParse(Environment.GetEnvironmentVariable("AAIM_PORT"), out p) && p > 0) return p;
            }
            catch { }
            return 8731;
        }

        private static string ArgValue(string[] args, string key)
        {
            if (args == null) return null;
            for (int i = 0; i < args.Length; i++)
            {
                if (args[i] == key && i + 1 < args.Length) return args[i + 1];
                if (args[i].StartsWith(key + "=", StringComparison.OrdinalIgnoreCase))
                    return args[i].Substring(key.Length + 1);
            }
            return null;
        }

        internal static bool Healthy(int port)
        {
            HttpWebResponse resp = null;
            try
            {
                HttpWebRequest req = (HttpWebRequest)WebRequest.Create("http://127.0.0.1:" + port + "/health");
                req.Proxy = null;
                req.Timeout = 900;
                req.ReadWriteTimeout = 900;
                req.KeepAlive = false;
                resp = (HttpWebResponse)req.GetResponse();
                return (int)resp.StatusCode == 200;
            }
            catch { return false; }
            finally { if (resp != null) resp.Close(); }
        }

        private static bool WaitHealthy(int port, int timeoutMs)
        {
            Stopwatch sw = Stopwatch.StartNew();
            while (sw.ElapsedMilliseconds < timeoutMs)
            {
                if (Healthy(port)) return true;
                Thread.Sleep(300);
            }
            return false;
        }
    }

    internal sealed class BrowserWindow : Form
    {
        internal WebView2 View;
        private bool wired;

        internal BrowserWindow()
        {
            Text = "Aaim";
            Rectangle wa = Screen.PrimaryScreen.WorkingArea;
            int w = Math.Min(1320, wa.Width - 60);
            int h = Math.Min(880, wa.Height - 60);
            if (w < 640) w = wa.Width;
            if (h < 480) h = wa.Height;
            Width = w;
            Height = h;
            // 允许系统分屏/半屏：760 会把 1366 宽屏幕的半屏（683）挡住。
            MinimumSize = new Size(Math.Min(480, w), Math.Min(400, h));
            StartPosition = FormStartPosition.CenterScreen;
            BackColor = Color.FromArgb(0xF9, 0xF8, 0xF8);
            try { Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath); }
            catch { }

            // 记住上次的窗口大小/位置/最大化状态
            bool hasSaved;
            Rectangle saved;
            bool savedMax;
            LoadWindowBounds(out hasSaved, out saved, out savedMax);
            if (hasSaved)
            {
                StartPosition = FormStartPosition.Manual;
                Bounds = saved;
                if (savedMax) WindowState = FormWindowState.Maximized;
                lastState = WindowState;
            }

            FormClosed += delegate { Program.Log("window closed"); };
            FormClosing += delegate(object s, FormClosingEventArgs e)
            {
                SaveWindowBounds();
                // 点窗口右上角 × 只收进托盘；真正退出走托盘菜单 / 更多 → 退出 Aaim。
                if (!Program.Quitting && e.CloseReason == CloseReason.UserClosing)
                {
                    e.Cancel = true;
                    Hide();
                    Program.ShowTrayTip();
                }
            };
            ResizeEnd += delegate { SaveWindowBounds(); };
            // 切走窗口 / 托盘退出前再存一次，避免某些关闭路径漏掉最后一次拖拽尺寸。
            Deactivate += delegate { SaveWindowBounds(); };
            View = new WebView2();
            View.Dock = DockStyle.Fill;
            View.DefaultBackgroundColor = Color.FromArgb(0xF9, 0xF8, 0xF8);
            Controls.Add(View);
        }

        private FormWindowState lastState = FormWindowState.Normal;

        protected override void OnResize(EventArgs e)
        {
            base.OnResize(e);
            if (WindowState != lastState)
            {
                lastState = WindowState;
                SaveWindowBounds();
            }
        }

        private static string WindowBoundsFile
        {
            get
            {
                string dir = Path.Combine(
                    Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Aaim");
                return Path.Combine(dir, "window.txt");
            }
        }

        private static void LoadWindowBounds(out bool has, out Rectangle rect, out bool maximized)
        {
            has = false;
            rect = Rectangle.Empty;
            maximized = false;
            try
            {
                string p = WindowBoundsFile;
                if (!File.Exists(p)) return;
                string[] parts = File.ReadAllText(p).Trim().Split(',');
                if (parts.Length < 5) return;
                int x, y, w, h, m;
                if (!int.TryParse(parts[0], out x) || !int.TryParse(parts[1], out y) ||
                    !int.TryParse(parts[2], out w) || !int.TryParse(parts[3], out h) ||
                    !int.TryParse(parts[4], out m)) return;
                if (w < 400 || h < 300) return;
                Rectangle wa = Screen.PrimaryScreen.WorkingArea;
                if (w > wa.Width) w = wa.Width;
                if (h > wa.Height) h = wa.Height;
                Rectangle r = new Rectangle(x, y, w, h);
                // 换过显示器/分辨率后旧坐标可能落在屏幕外：仍记住上次的大小，只把位置居中。
                bool onScreen = false;
                foreach (Screen s in Screen.AllScreens)
                {
                    Rectangle inter = Rectangle.Intersect(r, s.WorkingArea);
                    if (inter.Width >= 120 && inter.Height >= 80) { onScreen = true; break; }
                }
                if (!onScreen)
                {
                    r.X = wa.X + (wa.Width - w) / 2;
                    r.Y = wa.Y + (wa.Height - h) / 2;
                }
                rect = r;
                maximized = (m == 1);
                has = true;
            }
            catch { }
        }

        private void SaveWindowBounds()
        {
            try
            {
                // 最小化时 Bounds 是 (-32000,-32000,160,28)，必须用 RestoreBounds，
                // 否则「最小化后从托盘退出」会用假尺寸覆盖上次正常窗口大小。
                Rectangle r = WindowState == FormWindowState.Normal ? Bounds : RestoreBounds;
                if (r.IsEmpty || r.Width < 400 || r.Height < 300) return;
                int m = WindowState == FormWindowState.Maximized ? 1 : 0;
                string p = WindowBoundsFile;
                Directory.CreateDirectory(Path.GetDirectoryName(p));
                string tmp = p + ".tmp";
                File.WriteAllText(tmp,
                    string.Format("{0},{1},{2},{3},{4}", r.X, r.Y, r.Width, r.Height, m));
                File.Copy(tmp, p, true);
                File.Delete(tmp);
            }
            catch { }
        }

        internal async System.Threading.Tasks.Task InitAsync(string url)
        {
            Program.Log("window: EnsureCoreWebView2Async");
            await View.EnsureCoreWebView2Async(Program.Env);
            Program.Log("window: core ready");
            if (!wired)
            {
                Wire();
                wired = true;
            }
            // 先按亮色刷一次标题栏，网页加载后会立刻上报真实主题
            ApplyTheme(false, Color.FromArgb(0xF9, 0xF8, 0xF8), Color.FromArgb(0x1E, 0x23, 0x2C));
            try { await View.CoreWebView2.AddScriptToExecuteOnDocumentCreatedAsync(ThemeScript); }
            catch (Exception ex) { Program.Log("theme script failed: " + ex.Message); }
            if (!string.IsNullOrEmpty(url)) View.CoreWebView2.Navigate(url);
        }

        // 网页主题 → 原生标题栏：Win11 上把标题栏底色/文字色刷成页面配色，
        // 亮暗切换时同步刷新，避免「系统白条 + 界面深色」的割裂感。
        private void ApplyTheme(bool dark, Color bg, Color fg)
        {
            try
            {
                View.DefaultBackgroundColor = bg;
                BackColor = bg;
                Native.SetTitleBarTheme(Handle, dark, bg, fg);
                Native.SetRoundedCorners(Handle, WindowState != FormWindowState.Maximized);
                Program.Log("theme: dark=" + dark + " bg=" + bg.R.ToString("X2") + bg.G.ToString("X2") + bg.B.ToString("X2")
                    + " fg=" + fg.R.ToString("X2") + fg.G.ToString("X2") + fg.B.ToString("X2"));
            }
            catch (Exception ex)
            {
                Program.Log("theme apply failed: " + ex.Message);
            }
        }

        private static string JsonString(string json, string key)
        {
            string needle = "\"" + key + "\":\"";
            int i = json.IndexOf(needle, StringComparison.Ordinal);
            if (i < 0) return null;
            i += needle.Length;
            int j = json.IndexOf('"', i);
            if (j < 0) return null;
            return json.Substring(i, j - i);
        }

        // #rrggbb / rgb() / rgba()（半透明时返回 fallback，避免算出奇怪的颜色）
        private static Color ParseColor(string text, Color fallback)
        {
            if (string.IsNullOrEmpty(text)) return fallback;
            text = text.Trim();
            try
            {
                if (text[0] == '#')
                {
                    string hex = text.Substring(1);
                    if (hex.Length == 3)
                        hex = new string(new[] { hex[0], hex[0], hex[1], hex[1], hex[2], hex[2] });
                    if (hex.Length >= 6)
                    {
                        int r = Convert.ToInt32(hex.Substring(0, 2), 16);
                        int g = Convert.ToInt32(hex.Substring(2, 2), 16);
                        int b = Convert.ToInt32(hex.Substring(4, 2), 16);
                        return Color.FromArgb(r, g, b);
                    }
                }
                int lp = text.IndexOf('(');
                int rp = text.IndexOf(')');
                if (lp > 0 && rp > lp)
                {
                    string[] parts = text.Substring(lp + 1, rp - lp - 1).Split(',');
                    if (parts.Length >= 3)
                    {
                        if (parts.Length >= 4)
                        {
                            double a = double.Parse(parts[3].Trim(), System.Globalization.CultureInfo.InvariantCulture);
                            if (a < 0.999) return fallback;
                        }
                        int r = (int)double.Parse(parts[0].Trim(), System.Globalization.CultureInfo.InvariantCulture);
                        int g = (int)double.Parse(parts[1].Trim(), System.Globalization.CultureInfo.InvariantCulture);
                        int b = (int)double.Parse(parts[2].Trim(), System.Globalization.CultureInfo.InvariantCulture);
                        return Color.FromArgb(Math.Min(255, r), Math.Min(255, g), Math.Min(255, b));
                    }
                }
            }
            catch { }
            return fallback;
        }

        private const string ThemeScript = @"
(function(){
  if (window.__aaimThemeHook) return;
  window.__aaimThemeHook = true;
  function send(){
    try{
      var de = document.documentElement;
      var cs = getComputedStyle(de);
      var dark = (de.dataset.theme === 'dark');
      // 画布真实底色：暗色主题下 html 的 background 是 #0a0a0a，--bg-page 只用于亮色
      var bg = (cs.backgroundColor || '').trim();
      if (!bg || bg === 'transparent' || /rgba\(0,\s*0,\s*0,\s*0\)/.test(bg)) {
        bg = (cs.getPropertyValue('--bg-page') || '').trim();
      }
      var fg = (cs.getPropertyValue('--text') || '').trim();
      if (!bg) bg = dark ? '#0a0a0a' : '#f9f8f8';
      if (!fg) fg = dark ? '#eceef1' : '#1e232c';
      window.chrome.webview.postMessage({type:'aaim-theme', dark:dark, bg:bg, fg:fg});
    }catch(e){}
  }
  try { new MutationObserver(send).observe(document.documentElement, {attributes:true, attributeFilter:['data-theme']}); } catch(e){}
  window.addEventListener('load', send);
  document.addEventListener('DOMContentLoaded', send);
  if (window.matchMedia) { try { window.matchMedia('(prefers-color-scheme: dark)').addEventListener('change', send); } catch(e){} }
  setTimeout(send, 100); setTimeout(send, 500); setTimeout(send, 1500);
})();
";

        private void Wire()
        {
            CoreWebView2 core = View.CoreWebView2;
            core.Settings.IsStatusBarEnabled = false;
            core.Settings.AreDevToolsEnabled = true;
            core.Settings.IsSwipeNavigationEnabled = false;

            core.PermissionRequested += delegate(object s, CoreWebView2PermissionRequestedEventArgs e)
            {
                // 本地应用：麦克风（语音输入）、剪贴板等直接放行
                e.State = CoreWebView2PermissionState.Allow;
            };

            core.NewWindowRequested += OnNewWindowRequested;
            core.WindowCloseRequested += delegate { Close(); };

            core.WebMessageReceived += delegate(object s, CoreWebView2WebMessageReceivedEventArgs e)
            {
                try
                {
                    string json = e.WebMessageAsJson;
                    if (string.IsNullOrEmpty(json)) return;

                    // 界面右上角的自绘窗口按钮
                    if (json.IndexOf("\"type\":\"win\"", StringComparison.Ordinal) >= 0)
                    {
                        string action = JsonString(json, "action");
                        BeginInvoke((MethodInvoker)delegate
                        {
                            if (action == "min") WindowState = FormWindowState.Minimized;
                            else if (action == "max")
                                WindowState = WindowState == FormWindowState.Maximized
                                    ? FormWindowState.Normal : FormWindowState.Maximized;
                            else if (action == "close") Close();
                        });
                        return;
                    }

                    if (json.IndexOf("aaim-theme", StringComparison.Ordinal) < 0) return;
                    bool dark = json.IndexOf("\"dark\":true", StringComparison.Ordinal) >= 0;
                    Color bg = ParseColor(JsonString(json, "bg"), dark ? Color.FromArgb(0x10, 0x12, 0x16) : Color.FromArgb(0xF9, 0xF8, 0xF8));
                    Color fg = ParseColor(JsonString(json, "fg"), dark ? Color.FromArgb(0xE7, 0xEA, 0xF0) : Color.FromArgb(0x1E, 0x23, 0x2C));
                    ApplyTheme(dark, bg, fg);
                }
                catch { }
            };

            core.NavigationCompleted += delegate(object s, CoreWebView2NavigationCompletedEventArgs e)
            {
                Program.Log("navigation completed ok=" + e.IsSuccess + " windows=" + Program.Windows.Count);
                if (Environment.GetEnvironmentVariable("AAIM_SHELL_WINTEST") == "1" && !Program.WinTestDone)
                {
                    Program.WinTestDone = true;
                    // 自测：点一次右上角「最大化」，再点一次「还原」，验证 网页 → 外壳 的窗口控制链路
                    View.CoreWebView2.ExecuteScriptAsync("(document.querySelector('[data-win=max]')||{click:function(){}}).click(); 'ok'");
                    System.Threading.Tasks.Task.Delay(1500).ContinueWith(delegate
                    {
                        BeginInvoke((MethodInvoker)delegate
                        {
                            Program.Log("wintest after-max zoomed=" + (WindowState == FormWindowState.Maximized));
                            try
                            {
                                View.CoreWebView2.ExecuteScriptAsync("(document.querySelector('[data-win=max]')||{click:function(){}}).click(); 'ok'");
                            }
                            catch { }
                            System.Threading.Tasks.Task.Delay(1500).ContinueWith(delegate
                            {
                                BeginInvoke((MethodInvoker)delegate
                                {
                                    Program.Log("wintest after-restore zoomed=" + (WindowState == FormWindowState.Maximized));
                                });
                            });
                        });
                    });
                }
                if (Environment.GetEnvironmentVariable("AAIM_SHELL_SELFTEST") == "1" && !Program.SelftestDone)
                {
                    Program.SelftestDone = true;
                    // 自测：点一次顶栏的「新窗口」按钮，验证 window.open 被外壳接管
                    View.CoreWebView2.ExecuteScriptAsync(
                        "(function(){var b=document.getElementById('newWindowBtn'); if(b){b.click(); return 'clicked';} return 'no-button';})()");
                    System.Threading.Tasks.Task.Delay(2500).ContinueWith(delegate
                    {
                        Program.Log("selftest windows=" + Program.Windows.Count);
                    });
                }
            };

            core.ProcessFailed += delegate(object s, CoreWebView2ProcessFailedEventArgs e)
            {
                if (e.ProcessFailedKind == CoreWebView2ProcessFailedKind.RenderProcessExited)
                {
                    try { View.Reload(); }
                    catch { }
                }
            };

            core.DocumentTitleChanged += delegate
            {
                string t = View.CoreWebView2.DocumentTitle;
                if (string.IsNullOrEmpty(t)) t = "Aaim";
                if (t.Length > 60) t = t.Substring(0, 60);
                Text = t;
            };
        }

        private void OnNewWindowRequested(object sender, CoreWebView2NewWindowRequestedEventArgs e)
        {
            e.Handled = true;
            Program.Log("new window requested (handled) user=" + e.IsUserInitiated + " " + e.Uri);
            Program.CreateWindow(e.Uri, true);
        }
    }

    internal static class Native
    {
        private const uint JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE = 0x2000;
        private const int JobObjectExtendedLimitInformation = 9;

        [DllImport("shell32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        internal static extern int SetCurrentProcessExplicitAppUserModelID(string appId);

        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern IntPtr CreateJobObject(IntPtr attributes, string name);

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool SetInformationJobObject(IntPtr job, int infoClass,
            ref JOBOBJECT_EXTENDED_LIMIT_INFORMATION info, int length);

        [DllImport("kernel32.dll", SetLastError = true)]
        internal static extern bool AssignProcessToJobObject(IntPtr job, IntPtr process);

        [StructLayout(LayoutKind.Sequential)]
        private struct JOBOBJECT_BASIC_LIMIT_INFORMATION
        {
            public long PerProcessUserTimeLimit;
            public long PerJobUserTimeLimit;
            public uint LimitFlags;
            public UIntPtr MinimumWorkingSetSize;
            public UIntPtr MaximumWorkingSetSize;
            public uint ActiveProcessLimit;
            public UIntPtr Affinity;
            public uint PriorityClass;
            public uint SchedulingClass;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct IO_COUNTERS
        {
            public ulong ReadOperationCount;
            public ulong WriteOperationCount;
            public ulong OtherOperationCount;
            public ulong ReadTransferCount;
            public ulong WriteTransferCount;
            public ulong OtherTransferCount;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct JOBOBJECT_EXTENDED_LIMIT_INFORMATION
        {
            public JOBOBJECT_BASIC_LIMIT_INFORMATION BasicLimitInformation;
            public IO_COUNTERS IoInfo;
            public UIntPtr ProcessMemoryLimit;
            public UIntPtr JobMemoryLimit;
            public UIntPtr PeakProcessMemoryUsed;
            public UIntPtr PeakJobMemoryUsed;
        }

        internal static IntPtr CreateKillOnCloseJob()
        {
            IntPtr job = CreateJobObject(IntPtr.Zero, null);
            if (job == IntPtr.Zero) return IntPtr.Zero;
            JOBOBJECT_EXTENDED_LIMIT_INFORMATION info = new JOBOBJECT_EXTENDED_LIMIT_INFORMATION();
            info.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
            if (!SetInformationJobObject(job, JobObjectExtendedLimitInformation, ref info,
                Marshal.SizeOf(typeof(JOBOBJECT_EXTENDED_LIMIT_INFORMATION))))
            {
                return job;   // 设置失败也返回句柄，杀进程能力弱一点而已
            }
            return job;
        }

        // ---------- 标题栏配色（Win10 1809+ 深色标题栏 / Win11 自定义标题栏颜色） ----------
        [DllImport("dwmapi.dll")]
        private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attribute, ref int value, int size);

        private const int DWMWA_BORDER_COLOR = 34;          // Win11
        private const int DWMWA_CAPTION_COLOR = 35;         // Win11
        private const int DWMWA_TEXT_COLOR = 36;            // Win11
        private const int DWMWA_USE_IMMERSIVE_DARK_MODE = 20; // Win10 1809+ / Win11

        private static int ColorRef(Color c)
        {
            // COLORREF = 0x00BBGGRR
            return c.R | (c.G << 8) | (c.B << 16);
        }

        internal static void SetTitleBarTheme(IntPtr hwnd, bool dark, Color bg, Color fg)
        {
            if (hwnd == IntPtr.Zero) return;
            try
            {
                int mode = dark ? 1 : 0;
                // Win10 早期版本这个属性编号是 19，两个都试一次，失败的返回值忽略
                if (DwmSetWindowAttribute(hwnd, DWMWA_USE_IMMERSIVE_DARK_MODE, ref mode, 4) != 0)
                {
                    int legacy = 19;
                    DwmSetWindowAttribute(hwnd, legacy, ref mode, 4);
                }

                int caption = ColorRef(bg);
                DwmSetWindowAttribute(hwnd, DWMWA_CAPTION_COLOR, ref caption, 4);
                int border = ColorRef(bg);
                DwmSetWindowAttribute(hwnd, DWMWA_BORDER_COLOR, ref border, 4);
                int text = ColorRef(fg);
                DwmSetWindowAttribute(hwnd, DWMWA_TEXT_COLOR, ref text, 4);
            }
            catch { }
        }

        [DllImport("user32.dll")]
        internal static extern IntPtr GetForegroundWindow();

        // Win11：圆角（2=round, 1=don't round）
        private const int DWMWA_WINDOW_CORNER_PREFERENCE = 33;

        internal static void SetRoundedCorners(IntPtr hwnd, bool round)
        {
            if (hwnd == IntPtr.Zero) return;
            try
            {
                int pref = round ? 2 : 1;
                DwmSetWindowAttribute(hwnd, DWMWA_WINDOW_CORNER_PREFERENCE, ref pref, 4);
            }
            catch { }
        }
    }
}
